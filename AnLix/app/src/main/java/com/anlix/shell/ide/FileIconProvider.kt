package com.anlix.shell.ide

import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.widget.ImageView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.anlix.shell.R
import com.anlix.shell.files.FileCategory
import com.anlix.shell.files.FileTypeDetector
import com.anlix.shell.ide.extension.ExtensionManager
import org.json.JSONObject
import java.io.File

/**
 * Provides authentic, high-quality programming language and file-type icons
 * for the Code IDE file tree, open tabs, and folder pickers. Supports dynamic
 * custom icon themes installed via AnLix extensions.
 */
object FileIconProvider {

    data class IconInfo(
        @DrawableRes val iconRes: Int,
        @ColorRes val tintColorRes: Int? = null // null means preserve native multi-color vector branding
    )

    private var cachedThemeId: String? = null
    private var cachedThemeConfig: ThemeConfig? = null
    private var lastThemeCheckMs: Long = 0L

    // Resolving the active theme scans installed extensions on disk; doing
    // that on every RecyclerView bind janks scrolling. Re-check at most
    // every couple of seconds (theme changes still appear promptly).
    private const val THEME_CHECK_INTERVAL_MS = 2_000L

    private data class ThemeConfig(
        val baseDir: File,
        val iconDefs: Map<String, String>,
        val fileExtensions: Map<String, String>,
        val fileNames: Map<String, String>,
        val folderNames: Map<String, String>
    )

    fun getIconForFile(
        fileName: String,
        isDirectory: Boolean = false,
        isSymlink: Boolean = false
    ): IconInfo {
        if (isSymlink) {
            return IconInfo(R.drawable.ic_file_symlink)
        }
        if (isDirectory) {
            return IconInfo(R.drawable.ic_folder, R.color.ide_accent)
        }

        val lowerName = fileName.lowercase()

        // 1. Exact tool/config names and language-specific code icons win
        //    over the generic category icon (a .py file is Python first,
        //    "code" second).
        specificIconForName(lowerName)?.let { return it }

        // 2. Legacy extension icons that are more specific than (or not
        //    covered by) the category mapping. Video extensions are
        //    deliberately absent here: they fall through to the VIDEO
        //    category icon instead of the old shared media note.
        when (lowerName.substringAfterLast('.', "")) {
            "sql", "db", "sqlite" -> return IconInfo(R.drawable.ic_file_sql)
            "md", "markdown" -> return IconInfo(R.drawable.ic_file_markdown)
            "txt", "log", "conf", "cfg", "ini", "env" ->
                return IconInfo(R.drawable.ic_file_text)
            "zip", "tar", "gz", "7z", "rar", "bz2", "xz", "alx" ->
                return IconInfo(R.drawable.ic_file_archive)
            "png", "jpg", "jpeg", "gif", "svg", "webp", "ico", "bmp" ->
                return IconInfo(R.drawable.ic_file_image)
            "mp3", "wav", "ogg", "flac" -> return IconInfo(R.drawable.ic_file_media)
        }

        // 3. Everything else by detected category.
        return getIconForCategory(
            FileTypeDetector.categoryForName(fileName, isDirectory, isSymlink),
            fileName
        )
    }

    /**
     * Icon for an already-resolved [FileCategory] — e.g. after header
     * sniffing found the real type behind a missing or wrong extension.
     * [fileName] only refines categories that have name-specific icons
     * (a sniffed CODE file named "main.py" still gets the Python icon,
     * a sniffed TEXT "README.md" the Markdown one); the category itself
     * is trusted, never re-derived from the extension.
     */
    fun getIconForCategory(category: FileCategory, fileName: String = ""): IconInfo {
        val lowerName = fileName.lowercase()
        return when (category) {
            FileCategory.FOLDER -> IconInfo(R.drawable.ic_folder, R.color.ide_accent)
            FileCategory.SYMLINK -> IconInfo(R.drawable.ic_file_symlink)
            FileCategory.VIDEO -> IconInfo(R.drawable.ic_file_video)
            FileCategory.AUDIO -> IconInfo(R.drawable.ic_file_media)
            FileCategory.IMAGE -> IconInfo(R.drawable.ic_file_image)
            FileCategory.TEXT ->
                if (lowerName.endsWith(".md") || lowerName.endsWith(".markdown")) {
                    IconInfo(R.drawable.ic_file_markdown)
                } else {
                    IconInfo(R.drawable.ic_file_text)
                }
            FileCategory.PDF -> IconInfo(R.drawable.ic_file_pdf)
            FileCategory.DOCUMENT -> IconInfo(R.drawable.ic_file_document)
            FileCategory.SPREADSHEET -> IconInfo(R.drawable.ic_file_spreadsheet)
            FileCategory.PRESENTATION -> IconInfo(R.drawable.ic_file_presentation)
            FileCategory.ARCHIVE -> IconInfo(R.drawable.ic_file_archive)
            FileCategory.CODE ->
                specificIconForName(lowerName)
                    ?: IconInfo(R.drawable.ic_file, R.color.ide_accent)
            FileCategory.APK -> IconInfo(R.drawable.ic_file_apk)
            FileCategory.DATABASE -> IconInfo(R.drawable.ic_file_sql)
            FileCategory.FONT -> IconInfo(R.drawable.ic_file_font)
            FileCategory.EXECUTABLE -> IconInfo(R.drawable.ic_file_executable)
            FileCategory.UNKNOWN -> IconInfo(R.drawable.ic_file, R.color.text_secondary)
        }
    }

    /**
     * Exact-name and language-specific icons, or null when the name has
     * no specific icon. [lowerName] must already be lowercased.
     */
    private fun specificIconForName(lowerName: String): IconInfo? {
        when (lowerName) {
            "dockerfile", "docker-compose.yml", "docker-compose.yaml", ".dockerignore" ->
                return IconInfo(R.drawable.ic_file_docker)
            ".gitignore", ".gitmodules", ".gitattributes" ->
                return IconInfo(R.drawable.ic_file_git)
            "makefile", "cmakelists.txt" ->
                return IconInfo(R.drawable.ic_file_c)
            "package.json", "package-lock.json" ->
                return IconInfo(R.drawable.ic_file_javascript)
            "tsconfig.json" ->
                return IconInfo(R.drawable.ic_file_typescript)
            "cargo.toml", "cargo.lock" ->
                return IconInfo(R.drawable.ic_file_rust)
        }

        return when (lowerName.substringAfterLast('.', "")) {
            // Jupyter Notebook
            "ipynb" -> IconInfo(R.drawable.ic_file_jupyter)

            // Python
            "py", "pyw" -> IconInfo(R.drawable.ic_file_python)

            // HTML / Web Markup
            "html", "htm", "xhtml" -> IconInfo(R.drawable.ic_file_html)

            // CSS / Styling
            "css", "scss", "sass", "less" -> IconInfo(R.drawable.ic_file_css)

            // JavaScript
            "js", "mjs", "cjs" -> IconInfo(R.drawable.ic_file_javascript)

            // TypeScript
            "ts", "mts", "cts", "tsx", "jsx" -> IconInfo(R.drawable.ic_file_typescript)

            // C
            "c", "h" -> IconInfo(R.drawable.ic_file_c)

            // C++
            "cpp", "hpp", "cc", "cxx", "c++", "h++", "tpp" -> IconInfo(R.drawable.ic_file_cpp)

            // Java
            "java", "jar", "class" -> IconInfo(R.drawable.ic_file_java)

            // Kotlin
            "kt", "kts" -> IconInfo(R.drawable.ic_file_kotlin)

            // Rust
            "rs" -> IconInfo(R.drawable.ic_file_rust)

            // Go
            "go" -> IconInfo(R.drawable.ic_file_go)

            // Shell / Script
            "sh", "bash", "zsh", "fish" -> IconInfo(R.drawable.ic_file_sh)

            // Structured Data & Config
            "json" -> IconInfo(R.drawable.ic_file_json)
            "yaml", "yml" -> IconInfo(R.drawable.ic_file_yaml)
            "xml" -> IconInfo(R.drawable.ic_file_xml)

            else -> null
        }
    }

    private fun getActiveThemeConfig(context: android.content.Context): ThemeConfig? {
        val now = System.currentTimeMillis()
        if (now - lastThemeCheckMs < THEME_CHECK_INTERVAL_MS) {
            return cachedThemeConfig
        }
        lastThemeCheckMs = now
        val extManager = ExtensionManager.getInstance(context)
        val activeExt = extManager.getActiveIconTheme() ?: run {
            cachedThemeId = null
            cachedThemeConfig = null
            return null
        }

        if (cachedThemeId == activeExt.id && cachedThemeConfig != null) {
            return cachedThemeConfig
        }

        val configFile = activeExt.getIconThemeConfigFile() ?: return null
        return try {
            val json = JSONObject(configFile.readText(Charsets.UTF_8))
            val baseDir = configFile.parentFile ?: activeExt.installDir

            val iconDefs = mutableMapOf<String, String>()
            json.optJSONObject("iconDefinitions")?.let { defs ->
                val keys = defs.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val iconPath = defs.optJSONObject(k)?.optString("iconPath", "") ?: defs.optString(k, "")
                    if (iconPath.isNotBlank()) iconDefs[k] = iconPath
                }
            }

            // Read with the original JSON key, store under its lowercase form:
            // looking up the lowercased key directly throws for entries like
            // "Dockerfile"/"Makefile" and breaks the whole theme.
            fun lowercasedMap(obj: JSONObject?): Map<String, String> {
                if (obj == null) return emptyMap()
                val map = mutableMapOf<String, String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val rawKey = keys.next()
                    val value = obj.optString(rawKey, "")
                    if (value.isNotBlank()) map[rawKey.lowercase()] = value
                }
                return map
            }

            val fileExts = lowercasedMap(json.optJSONObject("fileExtensions"))
            val fileNames = lowercasedMap(json.optJSONObject("fileNames"))
            val folderNames = lowercasedMap(json.optJSONObject("folderNames"))

            ThemeConfig(baseDir, iconDefs, fileExts, fileNames, folderNames).also {
                cachedThemeId = activeExt.id
                cachedThemeConfig = it
            }
        } catch (e: Exception) {
            null
        }
    }

    // Bounded by bytes (8 MiB), not entry count: 150 full-resolution bitmaps
    // could otherwise pin hundreds of megabytes.
    private val bitmapLruCache = object : android.util.LruCache<String, android.graphics.Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    /** Decodes an icon downsampled to at most ~128px on its longest side. */
    private fun decodeIconBitmap(file: File): android.graphics.Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 128 && bounds.outHeight / (sample * 2) >= 128) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    /**
     * Applies the authentic file icon to an ImageView, checking active icon theme first,
     * and properly resetting or applying tint.
     */
    fun applyToFileImageView(
        imageView: ImageView,
        fileName: String,
        isDirectory: Boolean = false,
        isSymlink: Boolean = false
    ) {
        // Icon themes have no symlink concept; a link always shows the
        // link icon so it is never mistaken for its target.
        val theme = if (isSymlink) null else getActiveThemeConfig(imageView.context)
        if (theme != null) {
            val lowerName = fileName.lowercase()
            val iconDefKey = if (isDirectory) {
                theme.folderNames[lowerName] ?: theme.iconDefs["folder"]?.let { "folder" }
            } else {
                theme.fileNames[lowerName] ?: theme.fileExtensions[lowerName.substringAfterLast('.', "")]
            }

            if (iconDefKey != null) {
                val relPath = theme.iconDefs[iconDefKey] ?: iconDefKey
                // Theme-declared icon paths must stay inside the theme folder.
                val iconFile = try {
                    val base = theme.baseDir.canonicalFile
                    File(base, relPath).canonicalFile.takeIf {
                        !File(relPath).isAbsolute &&
                            it.path.startsWith(base.path + File.separator)
                    }
                } catch (e: Exception) {
                    null
                }
                if (iconFile != null && iconFile.isFile) {
                    val cached = bitmapLruCache.get(iconFile.absolutePath)
                    if (cached != null) {
                        imageView.setImageBitmap(cached)
                        imageView.imageTintList = null
                        imageView.clearColorFilter()
                        return
                    }
                    val bitmap = decodeIconBitmap(iconFile)
                    if (bitmap != null) {
                        bitmapLruCache.put(iconFile.absolutePath, bitmap)
                        imageView.setImageBitmap(bitmap)
                        imageView.imageTintList = null
                        imageView.clearColorFilter()
                        return
                    }
                }
            }
        }

        applyIconInfo(imageView, getIconForFile(fileName, isDirectory, isSymlink))
    }

    /**
     * Applies the icon for an already-resolved [category] (see
     * [getIconForCategory]). Bypasses icon themes on purpose: the caller
     * resolved the real type (e.g. by sniffing the header), and a theme
     * lookup by the possibly-wrong extension would undo that.
     */
    fun applyCategoryToImageView(
        imageView: ImageView,
        category: FileCategory,
        fileName: String = ""
    ) {
        applyIconInfo(imageView, getIconForCategory(category, fileName))
    }

    private fun applyIconInfo(imageView: ImageView, info: IconInfo) {
        imageView.setImageResource(info.iconRes)
        if (info.tintColorRes != null) {
            val color = ContextCompat.getColor(imageView.context, info.tintColorRes)
            imageView.imageTintList = ColorStateList.valueOf(color)
        } else {
            imageView.imageTintList = null
            imageView.clearColorFilter()
        }
    }
}
