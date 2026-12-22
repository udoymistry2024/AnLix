package com.anlix.shell.ui.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.media.ExifInterface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.anlix.shell.R
import com.anlix.shell.files.FileManagerCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Full-screen image viewer, Google Files style: the image owns the whole
 * screen, a slim top bar carries back / name / share / open-with, pinch
 * and double-tap zoom, and a horizontal swipe moves through the other
 * images of the same folder. Single tap hides/shows the top bar.
 */
class ImageViewerActivity : AppCompatActivity() {

    private lateinit var imageView: ZoomImageView
    private lateinit var topBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var counterView: TextView
    private lateinit var progress: ProgressBar

    private var paths: List<String> = emptyList()
    private var index: Int = 0
    private var loadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        paths = intent.getStringArrayListExtra(MediaIntents.EXTRA_PATHS) ?: emptyList()
        index = intent.getIntExtra(MediaIntents.EXTRA_INDEX, 0)
            .coerceIn(0, maxOf(0, paths.size - 1))
        if (paths.isEmpty()) {
            finish()
            return
        }

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        imageView = ZoomImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onSwipe = { direction -> showImage(index + direction) }
            onSingleTap = {
                topBar.visibility =
                    if (topBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        root.addView(imageView)

        progress = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER)
            visibility = View.GONE
        }
        root.addView(progress)

        topBar = buildTopBar()
        root.addView(topBar)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(dp(4), bars.top + dp(4), dp(4), dp(8))
            insets
        }

        setContentView(root)
        showImage(index)
    }

    private fun buildTopBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xB3000000.toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        bar.addView(iconButton(R.drawable.ic_arrow_back, "Back") { finish() })

        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        titleView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        counterView = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFB0BEC5.toInt())
            maxLines = 1
        }
        titles.addView(titleView)
        titles.addView(counterView)
        bar.addView(titles)

        bar.addView(iconButton(R.drawable.ic_share, "Share / export") {
            val file = currentFile()
            lifecycleScope.launch {
                val uri = withContext(Dispatchers.IO) {
                    MediaIntents.shareableUri(this@ImageViewerActivity, file)
                }
                if (uri != null) MediaIntents.share(this@ImageViewerActivity, file, uri)
                else toast("Could not prepare this image for sharing.")
            }
        })
        bar.addView(iconButton(R.drawable.ic_launch, "Open with…") {
            val file = currentFile()
            lifecycleScope.launch {
                val uri = withContext(Dispatchers.IO) {
                    MediaIntents.shareableUri(this@ImageViewerActivity, file)
                }
                if (uri != null) MediaIntents.openWith(this@ImageViewerActivity, file, uri)
                else toast("Could not prepare this image to open elsewhere.")
            }
        })
        return bar
    }

    private fun iconButton(iconRes: Int, description: String, action: () -> Unit) =
        ImageButton(this).apply {
            setImageResource(iconRes)
            setColorFilter(Color.WHITE)
            contentDescription = description
            background = null
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { action() }
        }

    private fun currentFile(): File = File(paths[index])

    private fun showImage(newIndex: Int) {
        if (newIndex !in paths.indices) {
            toast(if (newIndex < 0) "First image" else "Last image")
            return
        }
        index = newIndex
        val file = currentFile()
        titleView.text = file.name
        counterView.text = "${index + 1} / ${paths.size} · " +
            FileManagerCore.formatSize(file.length())
        progress.visibility = View.VISIBLE
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val drawable = withContext(Dispatchers.IO) { decodeImage(file) }
            progress.visibility = View.GONE
            if (drawable == null) {
                imageView.setImageDrawable(null)
                toast(
                    "Could not open \"${file.name}\". " +
                        "The image may be damaged or in an unsupported format."
                )
            } else {
                imageView.setImageDrawable(drawable)
                (drawable as? Animatable)?.start()
            }
        }
    }

    /**
     * Decodes [file] downsampled to a screen-friendly size, honouring EXIF
     * rotation. Animated GIF/WebP keeps its animation on Android 9+.
     */
    private fun decodeImage(file: File): android.graphics.drawable.Drawable? {
        val ext = file.extension.lowercase()
        if ((ext == "gif" || ext == "webp") &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            runCatching {
                val source = ImageDecoder.createSource(file)
                return ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    val longest = maxOf(info.size.width, info.size.height)
                    if (longest > MAX_PX) {
                        val scale = MAX_PX.toFloat() / longest
                        decoder.setTargetSize(
                            (info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1)
                        )
                    }
                }
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_PX) {
            sample *= 2
        }
        val bitmap = runCatching {
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        }.getOrNull() ?: return null
        return BitmapDrawable(resources, applyExifRotation(file, bitmap))
    }

    private fun applyExifRotation(file: File, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            ExifInterface(file.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bitmap
        }
        return runCatching {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycle()
            rotated
        }.getOrDefault(bitmap)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val MAX_PX = 2560
    }
}
