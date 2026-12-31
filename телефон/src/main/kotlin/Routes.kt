package work.maister.polka

import java.net.Inet4Address
import java.net.InetAddress

internal fun InetAddress.isTailAddress(): Boolean =
    this is Inet4Address && address[0].toInt() == 100 && address[1].toInt() in 64..127

internal fun tailAddress(value: String): InetAddress? {
    if (value.length !in 9..15 || value.count { it == '.' } != 3 || value.any { it !in '0'..'9' && it != '.' }) return null
    return runCatching { InetAddress.getByName(value) }.getOrNull()?.takeIf { it.isTailAddress() && it.hostAddress == value }
}

// OkHttp получает варианты соединения до отправки запроса.
internal fun routes(home: String, remote: String, vpn: Boolean, cellular: Boolean): List<InetAddress> {
    val tail = if (vpn) tailAddress(remote) else null
    if (tail != null && cellular) return listOf(tail)
    return listOfNotNull(InetAddress.getByName(home), tail).distinct()
}
