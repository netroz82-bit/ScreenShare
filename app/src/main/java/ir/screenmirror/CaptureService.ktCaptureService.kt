package ir.screenmirror

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import java.io.*
import java.net.*

class CaptureService : Service() {
    companion object {
        @Volatile var active=false
        @Volatile var connected=false
        @Volatile var decision=0
        const val TCP=48556
        const val UDP=48555
        const val ACTION_REQUEST="ir.screenmirror.INCOMING_REQUEST"
        fun decide(accept:Boolean) { decision=if(accept) 1 else -1 }
    }
    @Volatile private var alive=false
    private var proj:MediaProjection?=null
    private var vd:VirtualDisplay?=null
    private var enc:MediaCodec?=null
    private var server:ServerSocket?=null
    private var udp:DatagramSocket?=null
    private var client:Socket?=null
    private var lock:WifiManager.MulticastLock?=null

    override fun onBind(i:Intent?):IBinder?=null
    override fun onStartCommand(i:Intent?,f:Int,id:Int):Int {
        if(i==null || alive) return START_NOT_STICKY
        val ch="mirror"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(ch,"Screen share",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        val n=Notification.Builder(this,ch).setContentTitle("اشتراک صفحه فعال است")
            .setContentText("برای توقف، برنامه را باز کنید").setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open).build()
        if(Build.VERSION.SDK_INT>=29) startForeground(1,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(1,n)
        val data=i.getParcelableExtra<Intent>("data") ?: run { stopSelf(); return START_NOT_STICKY }
        val mm=getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p=mm.getMediaProjection(i.getIntExtra("code",0),data)
        p.registerCallback(object:MediaProjection.Callback(){ override fun onStop(){ stopSelf() } },null)
        proj=p
        val w0=i.getIntExtra("w",720); val h0=i.getIntExtra("h",1280); val dpi=i.getIntExtra("dpi",320)
        val scale=minOf(1f,1280f/maxOf(w0,h0))
        val w=(w0*scale).toInt()/16*16; val h=(h0*scale).toInt()/16*16
        lock=(applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createMulticastLock("mirror").apply { acquire() }
        alive=true; active=true; connected=false
        Thread { discovery() }.start()
        Thread { serve(w,h,dpi) }.start()
        return START_NOT_STICKY
    }
    private fun discovery() {
        try {
            val u=DatagramSocket(null).apply { reuseAddress=true; bind(InetSocketAddress(UDP)) }
            udp=u
            while(alive) {
                val p=DatagramPacket(ByteArray(128),128); u.receive(p)
                if(String(p.data,0,p.length)=="SM_DISCOVER") {
                    val r="SM_HERE".toByteArray()
                    u.send(DatagramPacket(r,r.size,p.address,p.port))
                }
            }
        } catch(_:Exception) {}
    }
    private fun serve(w:Int,h:Int,dpi:Int) {
        try {
            val ss=ServerSocket(TCP); server=ss
            while(alive) {
                val c=ss.accept(); c.tcpNoDelay=true; c.soTimeout=8000
                val input=DataInputStream(BufferedInputStream(c.getInputStream()))
                val output=DataOutputStream(BufferedOutputStream(c.getOutputStream(),65536))
                val request=try { input.readUTF()=="REQUEST" } catch(_:Exception) { false }
                if(!request) { c.close(); continue }
                decision=0
                sendBroadcast(Intent(ACTION_REQUEST).setPackage(packageName))
                val deadline=System.currentTimeMillis()+60000
                while(alive && decision==0 && System.currentTimeMillis()<deadline) Thread.sleep(150)
                val accepted=decision==1
                output.writeByte(if(accepted) 1 else 0); output.flush()
                if(!accepted) { c.close(); continue }
                c.soTimeout=0; client=c; connected=true
                output.writeInt(w); output.writeInt(h); output.flush()
                stream(output,w,h,dpi)
                break
            }
        } catch(_:Exception) {}
        if(alive) stopSelf()
    }
    private fun stream(out:DataOutputStream,w:Int,h:Int,dpi:Int) {
        val format=MediaFormat.createVideoFormat("video/avc",w,h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE,4500000)
            setInteger(MediaFormat.KEY_FRAME_RATE,30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1)
        }
        val encoder=MediaCodec.createEncoderByType("video/avc"); enc=encoder
        encoder.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface=encoder.createInputSurface(); encoder.start()
        vd=proj!!.createVirtualDisplay("mirror",w,h,dpi,DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,surface,null,null)

        var audio:AudioRecord?=null
        if(Build.VERSION.SDK_INT>=29) try {
            val config=AudioPlaybackCaptureConfiguration.Builder(proj!!)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            val af=AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val min=AudioRecord.getMinBufferSize(44100,AudioFormat.CHANNEL_IN_STEREO,AudioFormat.ENCODING_PCM_16BIT)
            audio=AudioRecord.Builder().setAudioFormat(af).setBufferSizeInBytes(maxOf(min,8192))
                .setAudioPlaybackCaptureConfig(config).build()
            if(audio.state==AudioRecord.STATE_INITIALIZED) audio.startRecording() else { audio.release(); audio=null }
        } catch(_:Exception) { audio=null }

        val info=MediaCodec.BufferInfo()
        val pcm=ByteArray(4096)
        while(alive && client?.isClosed==false) {
            val idx=encoder.dequeueOutputBuffer(info,20000)
            if(idx>=0) {
                val b=encoder.getOutputBuffer(idx)!!
                val bytes=ByteArray(info.size); b.position(info.offset); b.get(bytes)
                encoder.releaseOutputBuffer(idx,false)
                out.writeByte(if((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG)!=0) 1 else 2)
                out.writeInt(bytes.size); out.write(bytes); out.flush()
            }
            val ar=audio
            if(ar!=null) {
                val count=ar.read(pcm,0,pcm.size,AudioRecord.READ_NON_BLOCKING)
                if(count>0) {
                    out.writeByte(3); out.writeInt(count); out.write(pcm,0,count); out.flush()
                }
            }
        }
        try { audio?.stop(); audio?.release() } catch(_:Exception) {}
    }
    private fun q(f:()->Unit){try{f()}catch(_:Exception){}}
    override fun onDestroy() {
        alive=false; active=false; connected=false
        q{client?.close()}; q{server?.close()}; q{udp?.close()}
        q{vd?.release()}; q{enc?.stop()}; q{enc?.release()}; q{proj?.stop()}; q{lock?.release()}
        super.onDestroy()
    }
}
