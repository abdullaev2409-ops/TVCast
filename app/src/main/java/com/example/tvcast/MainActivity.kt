package com.example.tvcast

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import coil.load
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var imageView: ImageView
    private lateinit var info: TextView
    private lateinit var setup: View
    private lateinit var addr: EditText
    private lateinit var pass: EditText

    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val handler = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null
    private var generation = 0
    private var base = ""
    private var password = ""
    private var kind = "none"
    private var name = ""

    private val ticker = object : Runnable {
        override fun run() {
            sendState()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        playerView = findViewById(R.id.playerView)
        imageView = findViewById(R.id.imageView)
        info = findViewById(R.id.info)
        setup = findViewById(R.id.setup)
        addr = findViewById(R.id.addr)
        pass = findViewById(R.id.pass)

        // Разрешаем плееру следовать за перенаправлением http -> https (например, от Cloudflare).
        val httpFactory = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory))
            .build()
        playerView.player = player
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val chain = StringBuilder(error.errorCodeName)
                var c: Throwable? = error
                var depth = 0
                while (c != null && depth < 5) {
                    chain.append("\n").append(c.javaClass.simpleName).append(": ").append(c.message)
                    c = c.cause
                    depth++
                }
                runOnUiThread { showError("Ошибка воспроизведения видео:\n$chain") }
            }
        })

        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        base = prefs.getString("base", "") ?: ""
        password = prefs.getString("pass", "") ?: ""
        addr.setText(base.removePrefix("http://"))
        pass.setText(password)

        findViewById<Button>(R.id.save).setOnClickListener { saveAddress() }
        pass.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_DONE) { saveAddress(); true } else false
        }

        if (base.isEmpty()) showSetup() else connect()
        handler.post(ticker)
    }

    private fun saveAddress() {
        var a = addr.text.toString().trim().trimEnd('/')
        if (a.isEmpty()) return
        if (!a.startsWith("http")) a = "http://$a"
        base = a
        password = pass.text.toString()
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
            .putString("base", base).putString("pass", password).apply()
        setup.visibility = View.GONE
        connect()
    }

    private fun showSetup() {
        setup.visibility = View.VISIBLE
        addr.requestFocus()
    }

    private fun connect() {
        socket?.cancel()
        val gen = ++generation
        info.text = "Подключение к $base ..."
        val key = java.net.URLEncoder.encode(password, "UTF-8")
        val url = base.replaceFirst("http", "ws") + "/ws?role=tv&key=$key"
        socket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (gen != generation) return
                runOnUiThread { if (kind == "none") info.text = "Готово к показу\n$base\n\nМЕНЮ: сменить адрес" }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation) return
                runOnUiThread { runCatching { handle(JSONObject(text)) } }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(gen)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(gen)
        })
    }

    private fun lost(gen: Int) {
        if (gen != generation) return
        runOnUiThread {
            if (kind == "none") info.text = "Нет связи с $base\nПовтор через 3 секунды...\n\nМЕНЮ: сменить адрес"
            handler.postDelayed({ if (gen == generation) connect() }, 3000)
        }
    }

    private fun handle(m: JSONObject) {
        when (m.optString("type")) {
            "play" -> {
                name = m.optString("name")
                val url = base + m.getString("url")
                if (m.optString("kind") == "image") showImage(url) else showVideo(url)
            }
            "pause" -> player.pause()
            "resume" -> player.play()
            "seek" -> {
                val t = player.currentPosition + m.getLong("ms")
                val d = player.duration
                player.seekTo(if (d > 0) t.coerceIn(0, d) else t.coerceAtLeast(0))
            }
            "seekTo" -> player.seekTo(m.getLong("ms"))
            "stop" -> stopAll()
        }
        sendState()
    }

    private fun showVideo(url: String) {
        kind = "video"
        info.visibility = View.GONE
        imageView.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        player.play()
    }

    private fun showImage(url: String) {
        kind = "image"
        player.stop()
        info.visibility = View.GONE
        playerView.visibility = View.GONE
        imageView.visibility = View.VISIBLE
        imageView.load(url) {
            listener(onError = { _, result ->
                runOnUiThread { showError("Не удалось загрузить фото:\n" + result.throwable.message) }
            })
        }
    }

    private fun showError(text: String) {
        kind = "none"
        player.stop()
        playerView.visibility = View.GONE
        imageView.visibility = View.GONE
        info.visibility = View.VISIBLE
        info.text = text
    }

    private fun stopAll() {
        kind = "none"
        name = ""
        player.stop()
        playerView.visibility = View.GONE
        imageView.visibility = View.GONE
        info.visibility = View.VISIBLE
        info.text = "Готово к показу\n$base\n\nМЕНЮ: сменить адрес"
    }

    private fun sendState() {
        val s = JSONObject()
            .put("type", "state")
            .put("kind", kind)
            .put("name", name)
            .put("playing", kind == "video" && player.isPlaying)
            .put("pos", if (kind == "video") player.currentPosition else 0)
            .put("dur", if (kind == "video" && player.duration > 0) player.duration else 0)
        socket?.send(s.toString())
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU && setup.visibility != View.VISIBLE) { showSetup(); return true }
        if (keyCode == KeyEvent.KEYCODE_BACK && setup.visibility == View.VISIBLE && base.isNotEmpty()) {
            setup.visibility = View.GONE; return true
        }
        if (kind != "none" && setup.visibility != View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                    { if (player.isPlaying) player.pause() else player.play(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { player.seekTo(player.currentPosition + 10_000); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0)); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        generation++
        socket?.cancel()
        player.release()
        super.onDestroy()
    }
}
