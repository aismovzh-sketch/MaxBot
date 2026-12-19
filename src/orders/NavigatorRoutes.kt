package orders

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

object NavigatorRoutes {
    fun navigator(orders: List<OrderRecord>): String? {
        if (orders.isEmpty()) return null
        val last = orders.last()
        val parameters = mutableListOf("lat_to=${last.AddressLatitude}", "lon_to=${last.AddressLongitude}")
        orders.dropLast(1).forEachIndexed { index, order ->
            parameters.add("lat_via_$index=${order.AddressLatitude}"); parameters.add("lon_via_$index=${order.AddressLongitude}")
        }
        return "yandexnavi://build_route_on_map?" + parameters.joinToString("&")
    }
    fun maps(orders: List<OrderRecord>): String? = if (orders.isEmpty()) null else "https://yandex.ru/maps/?rtt=auto&rtext=" +
        URLEncoder.encode("~" + orders.joinToString("~") { "${it.AddressLatitude},${it.AddressLongitude}" }, StandardCharsets.UTF_8)
}
