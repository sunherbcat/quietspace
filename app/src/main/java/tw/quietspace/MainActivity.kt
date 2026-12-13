package tw.quietspace

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.media.*
import android.os.Bundle
import android.widget.*
import kotlin.math.*

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var gain: SeekBar
    @Volatile private var running = false
    @Volatile private var worker: Thread? = null
    private val rate = 48000
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 64, 32, 32) }
        fun label(s: String) = TextView(this).apply { text = s; textSize = 17f; layout.addView(this) }
        fun button(s: String, action: () -> Unit) { layout.addView(Button(this).apply { text = s; setOnClickListener { action() } }) }
        label("QuietSpace · 靜音空間 0.1").textSize = 26f
        label("實驗版：不是已驗證的室內降噪器。請勿靠近耳朵使用。")
        status = label("尚未啟動")
        label("補償增益（0–10%，非實際聲壓）")
        gain = SeekBar(this).apply { max = 10; progress = 2; layout.addView(this) }
        button("開始噪音監測") { start(false) }
        button("反向聲波實驗（最多 3 秒）") {
            AlertDialog.Builder(this).setTitle("低音量實驗")
                .setMessage("先將媒體音量調低，手機放在桌上。若聲音變大或不舒服，立即停止。可能完全無法降噪。")
                .setNegativeButton("取消", null).setPositiveButton("開始") { _, _ -> start(true) }.show()
        }
        button("立即停止") { running = false; status.text = "停止中" }
        label("顯示 dBFS 為數位訊號相對值，不是校正過的環境分貝。")
        setContentView(ScrollView(this).apply { addView(layout) })
    }
    override fun onStop() { running = false; super.onStop() }
    private fun start(play: Boolean) {
        if (worker != null) { status.text = "請先停止目前工作"; return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); status.text = "授權後請再次按開始"; return
        }
        val g = gain.progress / 100.0
        running = true
        worker = Thread { process(play, g) }.also { it.start() }
    }
    private fun process(play: Boolean, g: Double) {
        var rec: AudioRecord? = null
        var track: AudioTrack? = null
        var reason = "已停止"
        try {
            val n = 240
            val rb = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            require(rb > 0)
            val input = AudioRecord(MediaRecorder.AudioSource.UNPROCESSED, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(rb, n*4))
            rec = input; check(input.state == AudioRecord.STATE_INITIALIZED)
            val buf = ShortArray(n); val out = ShortArray(n); val history = DoubleArray(8192)
            var pos = 0; var count = 0; var frames = 0; var baseline = 0.0; var hp = 0.0; var lp = 0.0; var previous = 0.0
            val high = exp(-2*PI*80/rate); val low = 1-exp(-2*PI*300/rate)
            input.startRecording()
            val start = android.os.SystemClock.elapsedRealtime()
            while (running) {
                val elapsed = android.os.SystemClock.elapsedRealtime()-start
                if (play && elapsed >= 3500) { reason = "實驗時間結束"; break }
                val read = input.read(buf, 0, n, AudioRecord.READ_BLOCKING)
                check(read > 0) { "收音失敗" }
                var power = 0.0
                for (i in 0 until read) {
                    val x = buf[i]/32768.0; power += x*x
                    hp = high*(hp+x-previous); previous=x; lp += low*(hp-lp)
                    history[pos]=x; pos=(pos+1)%history.size; count=min(count+1,history.size)
                    out[i]=(-lp*g*32768).coerceIn(-512.0,512.0).toInt().toShort()
                }
                power /= read
                if (play && elapsed < 500) baseline=max(baseline,power)
                if (play && elapsed >= 500) {
                    if (power > max(0.0001, baseline*4) || power > 0.04) { reason="音量上升，安全停止"; break }
                    if (track == null) {
                        val tb=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT); require(tb>0)
                        val t=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(max(tb,n*4)).setTransferMode(AudioTrack.MODE_STREAM).setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build()
                        track=t; check(t.state==AudioTrack.STATE_INITIALIZED); t.setVolume(0.15f); t.play()
                    }
                    val t=checkNotNull(track)
                    check(t.write(out,0,read,AudioTrack.WRITE_NON_BLOCKING)>=0) { "播放失敗" }
                }
                frames++
                if (frames%40==0 && count==history.size) {
                    val data=DoubleArray(history.size){ history[(pos+it)%history.size] }
                    val hz=peak(data); val db=20*log10(max(1e-9,sqrt(power)))
                    runOnUiThread { status.text="${if(play) "反向輸出實驗" else "監測中"}\n低頻峰值：${hz.toInt()} Hz\n訊號：${"%.1f".format(db)} dBFS" }
                }
            }
        } catch(e: Exception) { reason="已停止：${e.message ?: "音訊錯誤"}" }
        finally {
            runCatching { track?.pause(); track?.flush() }; runCatching { track?.release() }
            runCatching { rec?.stop() }; runCatching { rec?.release() }
            running=false; worker=null; runOnUiThread { status.text=reason }
        }
    }
    // Radix-2 FFT with Hann window; search the target band only.
    private fun peak(data: DoubleArray): Double {
        val n=data.size; val re=DoubleArray(n){data[it]*(0.5-0.5*cos(2*PI*it/(n-1)))}; val im=DoubleArray(n)
        var j=0
        for(i in 1 until n){ var bit=n shr 1; while(j and bit != 0){j=j xor bit; bit=bit shr 1}; j=j xor bit; if(i<j){val t=re[i];re[i]=re[j];re[j]=t} }
        var len=2
        while(len<=n){ for(i in 0 until n step len){ for(k in 0 until len/2){ val a=i+k;val b=a+len/2;val angle=-2*PI*k/len;val r=re[b]*cos(angle)-im[b]*sin(angle);val m=re[b]*sin(angle)+im[b]*cos(angle);re[b]=re[a]-r;im[b]=im[a]-m;re[a]+=r;im[a]+=m } };len*=2 }
        val bin=(ceil(80.0*n/rate).toInt()..floor(300.0*n/rate).toInt()).maxByOrNull{re[it]*re[it]+im[it]*im[it]} ?: 0
        return bin.toDouble()*rate/n
    }
}
