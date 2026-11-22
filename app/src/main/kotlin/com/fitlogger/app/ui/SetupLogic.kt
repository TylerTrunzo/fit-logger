package com.fitlogger.app.ui

/** The walkthrough steps, in order. */
enum class SetupStep(val title: String, val reason: String, val button: String, val optional: Boolean = false) {
    BLUETOOTH(
        "Bluetooth",
        "The app needs permission to see nearby Bluetooth devices so it can talk to your OBDLink adapter.",
        "Allow Bluetooth",
    ),
    ADAPTER(
        "Your OBDLink adapter",
        "Pick the OBDLink MX+ from the Bluetooth devices already paired with this phone.",
        "Choose adapter",
    ),
    NOTIFICATIONS(
        "Notifications",
        "While a trip is being logged, Android requires a notification to be showing. It also tells you when logging stops.",
        "Allow notifications",
    ),
    LOCATION(
        "Location, while using the app",
        "Each trip records where you drove (GPS), so the trip list can show distance and speed.",
        "Allow location",
    ),
    BACKGROUND_LOCATION(
        "Location, all the time",
        "Needed so trips that start by themselves, while the app is closed, still get GPS. Choose \"Allow all the time\".",
        "Allow all the time",
    ),
    ACTIVITY(
        "Physical activity",
        "Lets the phone tell when you start driving, so logging can begin without you opening the app.",
        "Allow activity detection",
    ),
    BATTERY(
        "Battery: Unrestricted",
        "Needed so the app is allowed to start by itself. Choose Allow, so Android does not put it to sleep.",
        "Allow unrestricted battery",
    ),
    CAR_BLUETOOTH(
        "Your car's Bluetooth (optional)",
        "If you pick your car's Bluetooth audio device, logging also starts the moment the phone connects to the car.",
        "Choose car device",
        optional = true,
    ),
    ;

    /** What stops working when this step is left undone. */
    val consequence: String
        get() = when (this) {
            BLUETOOTH -> "The app cannot find or connect to the adapter at all."
            ADAPTER -> "The app does not know which adapter to connect to, so nothing can be logged."
            NOTIFICATIONS -> "Logging may be stopped by Android, and you will not see its status."
            LOCATION -> "Trips will have no GPS track, distance or speed."
            BACKGROUND_LOCATION -> "Trips that start by themselves will have no GPS."
            ACTIVITY -> "Logging will not start when you start driving; start it from the app."
            BATTERY -> "Logging may not start by itself, or may be stopped while the phone is idle."
            CAR_BLUETOOTH -> "Logging will not start when the phone connects to the car (the other starts still work)."
        }
}

/** What is currently granted or chosen. */
data class SetupState(
    val bluetooth: Boolean = false,
    val adapter: Boolean = false,
    val notifications: Boolean = false,
    val location: Boolean = false,
    val backgroundLocation: Boolean = false,
    val activity: Boolean = false,
    val battery: Boolean = false,
    val carBluetooth: Boolean = false,
) {
    fun isDone(step: SetupStep): Boolean = when (step) {
        SetupStep.BLUETOOTH -> bluetooth
        SetupStep.ADAPTER -> adapter
        SetupStep.NOTIFICATIONS -> notifications
        SetupStep.LOCATION -> location
        SetupStep.BACKGROUND_LOCATION -> backgroundLocation
        SetupStep.ACTIVITY -> activity
        SetupStep.BATTERY -> battery
        SetupStep.CAR_BLUETOOTH -> carBluetooth
    }

    /** Steps not done yet, in order (optional ones included). */
    fun remaining(): List<SetupStep> = SetupStep.entries.filter { !isDone(it) }

    /**
     * Whether [step] can be acted on yet: the adapter list needs Bluetooth permission, the car list too, and
     * "all the time" location is only offered after "while using the app" (Android requires that order).
     */
    fun available(step: SetupStep): Boolean = when (step) {
        SetupStep.ADAPTER, SetupStep.CAR_BLUETOOTH -> bluetooth
        SetupStep.BACKGROUND_LOCATION -> location
        else -> true
    }
}

/** The step to show first: the first one not done, or null when everything is done. */
fun firstStepToShow(state: SetupState): SetupStep? = state.remaining().firstOrNull()

/** The lines for the final summary: each skipped step with what will not work. */
fun skippedSummary(state: SetupState): List<Pair<SetupStep, String>> = state.remaining().map { it to it.consequence }
