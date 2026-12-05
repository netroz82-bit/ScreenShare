package ir.screenmirror

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.media.*
import android.os.Bundle
import android.view.*
import android.widget.*
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.util.Collections

class ViewerActivity:Activity(),SurfaceHolder.Callback {
    private lateinit var sv:SurfaceView
    private lateinit var st:TextView
    private lateinit var box:FrameLayout
    @Volatile private var alive=false
    private var sock:Socket?=null
    private var vw=0; private var vh=0
    override fun onCreate(b:Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility=5894
        box=FrameLayout(this).apply{setBackgroundColor(Color.BLACK)}
        sv=SurfaceView(this); sv.holder.addCallback(this); box.addView(sv,FrameLayout.LayoutParams(-1,-1))
        st=TextView(this).apply{setTextColor(Color.parseColor("#2196F3"));textSize=18f;gravity=Gravity.CENTER;text="در حال جستجوی دستگاه…"}
        box.addView(st,FrameLayout.LayoutParams(-1,-2,Gravity.CENTER))
        setContentView(box)
    }
    override fun surfaceCreated(h:SurfaceHolder){alive=true;val s=h.surface;Thread{receive(s)}.start()}
    override fun surfaceChanged(h:SurfaceHolder,f:Int,w:Int,hh:Int){}
    override fun surfaceDestroyed(h:SurfaceHolder){alive=false;try{sock?.close()}catch(_:Exception){}}
    override fun onConfigurationChanged(c:Configuration){super.onConfigurationChanged(c);box.post{fit()}}
    private fun msg(t:String){runOnUiThread{st.text=t;st.visibility=View.VISIBLE}}
    private fun fit(){if(vw==0)return;val m=resources.displayMetrics;val scale=minOf(m.widthPixels.toFloat()/vw,m.heightPixels.toFloat()/vh);sv.layoutParams=FrameLayout.LayoutParams((vw*scale).toInt(),(vh*scale).toInt(),Gravity.CENTER)}
    private fun broadcasts():List<InetAddress>{
        val list=mutableListOf(InetAddress.getByName("255.255.255.255"))
        try {
            val en=NetworkInterface.getNetworkInterfaces()
            if(en!=null) for(ni in Collections.list(en)) if(ni.isUp&&!ni.isLoopback) for(ia in ni.interfaceAddresses) ia.broadcast?.let{list.add(it)}
        } catch(_:Exception){}
        // Wi-Fi Direct: تمام آدرس‌های زیرشبکه گروه را هم امتحان می‌کنیم
        val base=P2pState.ownerIp?.substringBeforeLast('.') ?: (if(P2pState.connected) "192.168.49" else null)
        if(base!=null) for(x in 1..255) try{list.add(InetAddress.getByName("$base.$x"))}catch(_:Exception){}
        return list
    }
    private fun find():InetAddress? {
        val u=DatagramSocket();u.broadcast=true;u.soTimeout=700
        val query="SM_DISCOVER".toByteArray()
        try {
            repeat(30) {
                if(!alive)return null
                for(a in broadcasts())try{u.send(DatagramPacket(query,query.size,a,CaptureService.UDP))}catch(_:Exception){}
                try {val p=DatagramPacket(ByteArray(64),64);u.receive(p);if(String(p.data,0,p.length)=="SM_HERE")return p.address}
                catch(_:SocketTimeoutException){}
            }
        } finally {u.close()}
        return null
    }
    private fun receive(surface:Surface) {
        var decoder:MediaCodec?=null
        var track:AudioTrack?=null
        try {
            val ip=find()?:run{msg("دستگاهی پیدا نشد. دو گوشی را با Wi-Fi Direct (یا یک Wi-Fi مشترک) وصل کنید و در گوشی مقابل «اشتراک‌گذاری صفحه» را بزنید.");return}
            msg("در حال ارسال درخواست اتصال به دستگاه…")
            val s=Socket();sock=s;s.connect(InetSocketAddress(ip,CaptureService.TCP),5000);s.tcpNoDelay=true
            val out=DataOutputStream(s.getOutputStream())
            val input=DataInputStream(BufferedInputStream(s.getInputStream(),65536))
            out.writeUTF("REQUEST");out.flush()
            if(input.readByte().toInt()!=1){msg("درخواست اتصال توسط کاربر رد شد یا زمان آن تمام شد.");return}
            vw=input.readInt();vh=input.readInt()
            val sampleRate=44100
            val channel=AudioFormat.CHANNEL_OUT_STEREO
            val min=AudioTrack.getMinBufferSize(sampleRate,channel,AudioFormat.ENCODING_PCM_16BIT)
            track=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate).setChannelMask(channel).build())
                .setBufferSizeInBytes(maxOf(min,8192)).setTransferMode(AudioTrack.MODE_STREAM).build()
            track.play()
            runOnUiThread{fit();st.visibility=View.GONE}
            while(alive) {
                val type=input.readByte().toInt()
                val size=input.readInt()
                if(size<=0||size>8*1024*1024)throw IOException("Invalid frame")
                val data=ByteArray(size);input.readFully(data)
                when(type) {
                    1 -> {
                        try{decoder?.stop();decoder?.release()}catch(_:Exception){}
                        val f=MediaFormat.createVideoFormat("video/avc",vw,vh)
                        f.setByteBuffer("csd-0",ByteBuffer.wrap(data))
                        val d=MediaCodec.createDecoderByType("video/avc");d.configure(f,surface,null,0);d.start();decoder=d
                    }
                    2 -> {
                        val d=decoder?:continue
                        val ix=d.dequeueInputBuffer(10000)
                        if(ix>=0){val b=d.getInputBuffer(ix)!!;b.clear();b.put(data);d.queueInputBuffer(ix,0,size,System.nanoTime()/1000,0)}
                        val info=MediaCodec.BufferInfo();var oi=d.dequeueOutputBuffer(info,0)
                        while(oi>=0){d.releaseOutputBuffer(oi,true);oi=d.dequeueOutputBuffer(info,0)}
                    }
                    3 -> track?.write(data,0,size,AudioTrack.WRITE_BLOCKING)
                }
            }
        } catch(e:Exception) {if(alive)msg("ارتباط قطع شد.")}
        finally {
            try{decoder?.stop();decoder?.release()}catch(_:Exception){}
            try{track?.stop();track?.release()}catch(_:Exception){}
            try{sock?.close()}catch(_:Exception){}
        }
    }
    override fun onBackPressed(){alive=false;try{sock?.close()}catch(_:Exception){};super.onBackPressed()}
}
