package work.maister.polka

import androidx.compose.runtime.Immutable
import java.text.Collator
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber

@Immutable @Serializable
data class Entry(
    @ProtoNumber(1) val name: String = "",
    @ProtoNumber(2) val kind: Int = 0,
    @ProtoNumber(3) val size: Long = 0,
    @ProtoNumber(4) val mtime: Long = 0,
    @ProtoNumber(5) val count: Int = 0,
    @ProtoNumber(6) val parent: String = "",
    @ProtoNumber(7) val identity: String = "",
    @ProtoNumber(8) val version: String = "",
) {
    val hidden get() = name.startsWith('.')
    val isFolder get() = kind == Kind.FOLDER
    val ext get() = name.substringAfterLast('.', "")
    val pictured get() = kind == Kind.IMAGE || kind == Kind.VIDEO || kind == Kind.PDF || kind == Kind.AUDIO
}

@Immutable @Serializable
data class Listing(@ProtoNumber(1) val entries: List<Entry> = emptyList(), @ProtoNumber(2) val free: Long = 0)
@Immutable @Serializable
data class SemanticListing(
    @ProtoNumber(1) val status: String = "",
    @ProtoNumber(2) val message: String = "",
    @ProtoNumber(3) val entries: List<Entry> = emptyList(),
    @ProtoNumber(4) val scopeLabel: String = "",
    @ProtoNumber(5) val indexed: Int? = null,
    @ProtoNumber(6) val observations: Int? = null,
    @ProtoNumber(7) val skippedNoncurrent: Int = 0,
    @ProtoNumber(8) val returned: Int = 0,
    @ProtoNumber(9) val indexLimit: Int = 0,
)
@Serializable data class Root(@ProtoNumber(1) val id: String = "", @ProtoNumber(2) val name: String = "")
@Serializable data class Roots(@ProtoNumber(1) val host: String = "", @ProtoNumber(2) val roots: List<Root> = emptyList(),
    @ProtoNumber(3) val places: List<Place> = emptyList(), @ProtoNumber(4) val hidden: Boolean = false,
    @ProtoNumber(5) val tailscale: String = "")
@Immutable @Serializable
data class Place(@ProtoNumber(1) val name: String = "", @ProtoNumber(2) val addr: String = "", @ProtoNumber(3) val role: Int = 0,
    @ProtoNumber(4) val free: Long = 0, @ProtoNumber(5) val total: Long = 0, @ProtoNumber(6) val path: String = "",
    @ProtoNumber(7) val status: String = "")
object Role { const val BOOKMARK = 0; const val HOME = 1; const val DISK = 7 }

object Kind {
    const val OTHER = 0; const val FOLDER = 1; const val IMAGE = 2; const val VIDEO = 3; const val AUDIO = 4; const val PDF = 5
    const val TEXT = 6; const val DOCUMENT = 7; const val SHEET = 8; const val ARCHIVE = 9; const val APP = 10; const val WEB = 11
}

enum class Sort(val label: String) { Time("Сначала новые"), Name("По имени"), Size("Сначала большие") }

private val ru = Locale.forLanguageTag("ru")
private val abc = Collator.getInstance(ru)
private val digits = Regex("\\d+")

/** «Файл 2» раньше «Файл 10»: числа сравниваем как числа. */
val byName = Comparator<String> { a, b ->
    abc.compare(a.replace(digits) { it.value.trimStart('0').padStart(12, '0') }, b.replace(digits) { it.value.trimStart('0').padStart(12, '0') })
}

fun List<Entry>.arranged(s: Sort): List<Entry> {
    val inner: Comparator<Entry> = when (s) {
        Sort.Time -> compareByDescending { it.mtime }
        Sort.Name -> compareBy(byName) { it.name }
        Sort.Size -> compareByDescending<Entry> { if (it.isFolder) it.count.toLong() else it.size }
    }
    return sortedWith(compareByDescending<Entry> { it.isFolder }.then(inner))
}

fun size(b: Long): String = when {
    b < 1000 -> "$b Б"
    b < 1_000_000 -> "${b / 1000} КБ"
    b < 100_000_000 -> String.format(ru, "%.1f МБ", b / 1e6)
    b < 1_000_000_000 -> "${b / 1_000_000} МБ"
    else -> String.format(ru, "%.1f ГБ", b / 1e9)
}

fun plural(n: Int, one: String, few: String, many: String): String {
    val w = when { n % 100 in 11..14 -> many; n % 10 == 1 -> one; n % 10 in 2..4 -> few; else -> many }
    return "$n $w"
}

private val hm = DateTimeFormatter.ofPattern("HH:mm", ru)
private val dm = DateTimeFormatter.ofPattern("d MMM", ru)
private val dmy = DateTimeFormatter.ofPattern("d MMM yyyy", ru)
fun moment(ms: Long): String {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val today = LocalDate.now()
    return when (t.toLocalDate()) {
        today -> "сегодня, ${hm.format(t)}"
        today.minusDays(1) -> "вчера, ${hm.format(t)}"
        else -> if (t.year == today.year) dm.format(t).trimEnd('.') else dmy.format(t)
    }
}

/** Длинное имя переносится по своим швам: после «_», «-», точки и перед заглавной, а не посреди слова. */
private val seams = Regex("(?<=[_.\\-])(?=[^_.\\-])|(?<=\\p{Ll})(?=\\p{Lu})")
fun String.breakable(): String {
    // Расширение держится за имя: «.jpg» отдельной строкой читался бы как обрывок.
    val tail = lastIndexOf('.').takeIf { it > 0 && length - it <= 6 } ?: length
    val stem = substring(0, tail).replace(seams, "\u200B")
    // Длинный хвост без швов (коды, хеши) иначе порвался бы внутри расширения: «.mp|3».
    val last = stem.length - stem.lastIndexOf('\u200B') - 1
    val cut = if (last > 8 && last + length - tail > 12) stem.dropLast(4) + "\u200B" + stem.takeLast(4) else stem
    return cut + substring(tail)
}
