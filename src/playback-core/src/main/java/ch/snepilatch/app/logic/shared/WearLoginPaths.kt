package ch.snepilatch.app.logic.shared

/** The Wear Data Layer message paths the watch app signs in over, shared by both ends. */
object WearLoginPaths {
    /** Watch to phone: send me your login. */
    const val REQUEST = "/snepilatch/login-request"

    /** Phone to watch: the login cookies as a flat JSON object, or an empty payload when signed out. */
    const val LOGIN = "/snepilatch/login"
}
