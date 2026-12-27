package dev.local.veil.core
import kotlinx.serialization.json.JsonPrimitive
enum class SplitMode { OFF, INCLUDE, EXCLUDE }
enum class TcpStack(val wire: String) { USER("user") }
enum class ServerDnsMode(val wire: String) { AUTO("auto") }
class RoutingRule
data class DnsSettings(val rules: List<RoutingRule> = emptyList())
class ServerGroup(val id: String, val source: String?)
data class ProxyConfig(val id: String, val name: String = id, val source: String? = "source-$id")
fun ProxyConfig.coreInput(): Any = JsonPrimitive(id)
object TunAddress {
    const val IPV4 = "192.0.2.1"
    const val IPV6 = "2001:db8::1"
    const val IPV4_PREFIX = 24
    const val IPV6_PREFIX = 64
}
