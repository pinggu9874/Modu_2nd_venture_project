package safety.delivery

object DefaultRouteChecks {
    @JvmStatic fun main(args: Array<String>) {
        val route = DefaultRoute("school-wifi")
        check(!route.transition("school-wifi"))
        check(route.transition("egg-wifi"))
        check(!route.lost("school-wifi", "egg-wifi"))
        check(route.selected == "egg-wifi")
        check(route.lost("egg-wifi", "cell"))
        check(!route.transition("cell"))
        check(route.lost("cell", "cell"))
        check(route.selected == null)
        check(!route.lost("cell", null))
        check(route.transition("school-wifi"))
        println("DefaultRouteChecks passed: 10")
    }
}
