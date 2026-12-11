package dev.wildware.agents

/**
 * What a file needs to go up with a message, for every app: a name and a type the dashboard takes.
 * The phones' pickers and share sheets (Swift and Android) run what they are handed through here,
 * so any file from any app goes up as itself. There is no limit on size: big files go straight to
 * the bucket ([DirectUpload]), and only the team's storage allowance stops them.
 */
object Attachable {
    /**
     * The most the iPhone's share sheet reads of one file. It reads each file whole, and iOS stops a
     * share sheet past a little memory. The app itself reads files a piece at a time, at any size.
     */
    const val ShareSheetBytes: Long = 25L * 1024 * 1024

    /** The longest name the dashboard keeps. */
    const val MaxNameLength = 255

    /** A type as the dashboard checks it: `type/subtype`, lower case, each part at most 63 characters. */
    private val Type = Regex("^[a-z0-9][a-z0-9!#$&^_.+-]{0,62}/[a-z0-9][a-z0-9!#$&^_.+-]{0,62}$")

    /** The most of a file the iPhone's share sheet reads into memory ([ShareSheetBytes]), whatever its type. */
    @Suppress("UNUSED_PARAMETER")
    fun maxBytes(mimeType: String): Long = ShareSheetBytes

    /** Why a file of [bytes] bytes can't go, in words for the owner, or null when it can. Only an empty one can't. */
    @Suppress("UNUSED_PARAMETER")
    fun refusal(name: String, mimeType: String, bytes: Long): String? =
        if (bytes <= 0) "$name is empty, so it was left out." else null

    /**
     * [raw] as a name the dashboard keeps: no folders, no control or invisible characters (the
     * dashboard refuses a name with any), at most [MaxNameLength] characters with its extension
     * kept. Blank, it is [fallback].
     */
    fun fileName(raw: String?, fallback: String = "file"): String {
        val base = raw.orEmpty().replace('\\', '/').substringAfterLast('/')
        val clean = buildString {
            var i = 0
            while (i < base.length) {
                val c = base[i]
                val pair = c.isHighSurrogate() && i + 1 < base.length && base[i + 1].isLowSurrogate()
                val code = if (pair) 0x10000 + ((c.code - 0xD800) shl 10) + (base[i + 1].code - 0xDC00) else c.code
                val width = if (pair) 2 else 1
                if (!isHidden(code)) appendRange(base, i, i + width)
                i += width
            }
        }.trim()
        val name = clean.ifEmpty { fallback }
        if (name.length <= MaxNameLength) return name
        val ext = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length < 16 }
        return if (ext == null) name.take(MaxNameLength) else name.take(MaxNameLength - ext.length - 1).trimEnd() + "." + ext
    }

    /**
     * The type to send a file called [name] as. [raw] is what the other app said, when it said
     * anything: used when it is a real type, but a bare "application/octet-stream" (or nothing,
     * or a wildcard) gives way to what the name says.
     */
    fun mimeType(raw: String?, name: String): String {
        val plain = raw?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return if (Type.matches(plain) && plain != Download && '*' !in plain) plain else typeOf(name)
    }

    /** The type of a file from its name, for what the clipboard, drops and other apps don't say. */
    fun typeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "heic" -> "image/heic"
        "svg" -> "image/svg+xml"
        "pdf" -> "application/pdf"
        "txt", "log", "md" -> "text/plain"
        "csv" -> "text/csv"
        "html", "htm" -> "text/html"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "yaml", "yml" -> "application/yaml"
        "zip" -> "application/zip"
        "gz", "tgz" -> "application/gzip"
        "tar" -> "application/x-tar"
        "7z" -> "application/x-7z-compressed"
        "rtf" -> "application/rtf"
        "glb" -> "model/gltf-binary"
        "gltf" -> "model/gltf+json"
        "obj" -> "model/obj"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xls" -> "application/vnd.ms-excel"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "ppt" -> "application/vnd.ms-powerpoint"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "mp3" -> "audio/mpeg"
        "m4a", "aac" -> "audio/mp4"
        "wav" -> "audio/wav"
        "ogg", "oga", "opus" -> "audio/ogg"
        else -> Download
    }

    /** A file the dashboard only offers to download. */
    private const val Download = "application/octet-stream"

    /** A picture that goes up as its own bytes: [typeIdentifier] is the iPhone's name for its kind. */
    data class KeptPicture(val typeIdentifier: String, val mimeType: String, val fileExtension: String)

    /** Pictures that can move. Turned into a JPEG, as other photos are, they would freeze on their first frame. */
    private val MovingPictures = listOf(
        KeptPicture("com.compuserve.gif", "image/gif", "gif"),
        KeptPicture("org.webmproject.webp", "image/webp", "webp"),
    )

    /**
     * Of the kinds a picture from the iPhone's photo picker or share sheet comes in (its type
     * identifiers), the one to send as it is, or null to send it as a JPEG.
     */
    fun keptPicture(typeIdentifiers: List<String>): KeptPicture? = MovingPictures.firstOrNull { it.typeIdentifier in typeIdentifiers }

    /**
     * Control, zero-width and text-direction characters, which the dashboard refuses in a name
     * (they can make `exe` read as `pdf`): Unicode's control and format characters.
     */
    private fun isHidden(code: Int): Boolean = when {
        code < 0x20 || code in 0x7f..0x9f -> true
        code < 0x10000 -> code.toChar().category == CharCategory.FORMAT
        else -> code == 0x110BD || code == 0x110CD || code in 0x13430..0x1343F || code in 0x1BCA0..0x1BCA3 ||
            code in 0x1D173..0x1D17A || code == 0xE0001 || code in 0xE0020..0xE007F
    }
}
