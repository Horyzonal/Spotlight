package zone.hory.spotlight.ui

object NotificationHistoryCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        check(notificationAge(1000, 999) == "[0 seconds ago]")
        check(notificationAge(1000, 1999) == "[0 seconds ago]")
        check(notificationAge(1000, 2000) == "[1 second ago]")
        check(notificationAge(1000, 3000) == "[2 seconds ago]")
        repeat(205) { ToastManager.show("title", "message $it") }
        val history = ToastManager.history()
        check(history.size == 200)
        check(history.first().message == "message 204")
        check(history.last().message == "message 5")
        ToastManager.show("new", "new")
        check(history.size == 200 && history.first().message == "message 204")
    }
}
