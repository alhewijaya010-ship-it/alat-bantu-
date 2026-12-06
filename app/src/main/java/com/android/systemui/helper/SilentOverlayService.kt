package com.android.systemui.helper

import android.app.Service
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.*
import android.widget.ImageView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class SilentOverlayService : Service() {
    private lateinit var windowManager: WindowManager
    private var bubbleView: View? = null
    private var boxView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var boxParams: WindowManager.LayoutParams? = null
    private var mediaProjection: MediaProjection? = null
    private var imageReader: ImageReader? = null
    private var resultCode: Int = 0
    private var resultData: Intent? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        resultCode = intent?.getIntExtra("resultCode", 0) ?: 0
        resultData = intent?.getParcelableExtra("data")
        createBubble()
        createBox()
        return START_STICKY
    }

    private fun createBubble() {
        bubbleView = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_search)
            alpha = 0.1f
            setBackgroundColor(Color.TRANSPARENT)
        }
        params = WindowManager.LayoutParams(60, 60,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 100; y = 500
        }
        bubbleView?.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0; private var initialY = 0
            private var touchX = 0f; private var touchY = 0f
            private var moving = false
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params!!.x; initialY = params!!.y
                        touchX = event.rawX; touchY = event.rawY
                        moving = false; return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (Math.abs(event.rawX - touchX) > 10 || Math.abs(event.rawY - touchY) > 10) moving = true
                        params!!.x = initialX + (event.rawX - touchX).toInt()
                        params!!.y = initialY + (event.rawY - touchY).toInt()
                        windowManager.updateViewLayout(bubbleView, params); return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moving) triggerSearch()
                        return true
                    }
                }
                return false
            }
        })
        windowManager.addView(bubbleView, params)
    }

    private fun createBox() {
        boxView = View(this).apply {
            background = GradientDrawable().apply {
                setStroke(3, Color.parseColor("#FFA500"))
                setColor(Color.TRANSPARENT)
            }
            alpha = 0.3f
        }
        boxParams = WindowManager.LayoutParams(600, 400,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.CENTER
        }
        boxView?.setOnTouchListener(object : View.OnTouchListener {
            private var ix = 0; private var iy = 0
            private var tx = 0f; private var ty = 0f
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        ix = boxParams!!.x; iy = boxParams!!.y
                        tx = event.rawX; ty = event.rawY; return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        boxParams!!.x = ix + (event.rawX - tx).toInt()
                        boxParams!!.y = iy + (event.rawY - ty).toInt()
                        windowManager.updateViewLayout(boxView, boxParams); return true
                    }
                }
                return false
            }
        })
        windowManager.addView(boxView, boxParams)
    }

    private fun triggerSearch() {
        bubbleView?.visibility = View.GONE
        boxView?.visibility = View.GONE
        Handler(Looper.getMainLooper()).postDelayed({ startCapture() }, 100)
    }

    private fun startCapture() {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        if (resultData != null) {
            mediaProjection = mpm.getMediaProjection(resultCode, resultData!!)
            val m = resources.displayMetrics
            imageReader = ImageReader.newInstance(m.widthPixels, m.heightPixels, PixelFormat.RGBA_8888, 2)
            mediaProjection?.createVirtualDisplay("Cap", m.widthPixels, m.heightPixels, m.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader?.surface, null, null)
            Handler(Looper.getMainLooper()).postDelayed({ processFrame(m.widthPixels, m.heightPixels) }, 50)
        }
    }

    private fun processFrame(w: Int, h: Int) {
        val img = imageReader?.acquireLatestImage()
        img?.let {
            val buf = it.planes[0].buffer
            val ps = it.planes[0].pixelStride
            val rs = it.planes[0].rowStride
            val rp = rs - ps * w
            val bmp = Bitmap.createBitmap(w + rp / ps, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buf)
            it.close()
            
            val loc = IntArray(2)
            boxView?.getLocationOnScreen(loc)
            val cx = loc[0].coerceIn(0, w - 1)
            val cy = loc[1].coerceIn(0, h - 1)
            val cw = (boxParams?.width ?: 600).coerceAtMost(w - cx)
            val ch = (boxParams?.height ?: 400).coerceAtMost(h - cy)
            
            val crop = Bitmap.createBitmap(bmp, cx, cy, cw, ch)
            doOCR(crop)
        }
        mediaProjection?.stop()
        bubbleView?.visibility = View.VISIBLE
        boxView?.visibility = View.VISIBLE
    }

    private fun doOCR(bmp: Bitmap) {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        recognizer.process(InputImage.fromBitmap(bmp, 0)).addOnSuccessListener { res ->
            if (res.text.isNotBlank()) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(res.text)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                Toast.makeText(this, "Teks kosong", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        bubbleView?.let { windowManager.removeView(it) }
        boxView?.let { windowManager.removeView(it) }
        mediaProjection?.stop()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
