package com.tuxundl.android.common.constants

import com.tuxundl.android.common.util.packageName

object Intents {
    // Public
    val ACTION_PROVIDE_URL = "$packageName.action.PROVIDE_URL"
    val ACTION_START_CLASH = "$packageName.action.START_CLASH"
    val ACTION_STOP_CLASH = "$packageName.action.STOP_CLASH"
    val ACTION_TOGGLE_CLASH = "$packageName.action.TOGGLE_CLASH"

    const val EXTRA_NAME = "name"

    // Self
    val ACTION_SERVICE_RECREATED = "$packageName.intent.action.CLASH_RECREATED"
    val ACTION_CLASH_STARTING = "$packageName.intent.action.CLASH_STARTING"
    val ACTION_CLASH_STARTED = "$packageName.intent.action.CLASH_STARTED"
    val ACTION_CLASH_STOPPED = "$packageName.intent.action.CLASH_STOPPED"
    val ACTION_CLASH_REQUEST_STOP = "$packageName.intent.action.CLASH_REQUEST_STOP"
    val ACTION_PROFILE_CHANGED = "$packageName.intent.action.PROFILE_CHANGED"
    val ACTION_PROFILE_UPDATE_COMPLETED = "$packageName.intent.action.PROFILE_UPDATE_COMPLETED"
    val ACTION_PROFILE_UPDATE_FAILED = "$packageName.intent.action.PROFILE_UPDATE_FAILED"
    val ACTION_PROFILE_REQUEST_UPDATE = "$packageName.intent.action.REQUEST_UPDATE"
    val ACTION_PROFILE_SCHEDULE_UPDATES = "$packageName.intent.action.SCHEDULE_UPDATES"
    val ACTION_PROFILE_LOADED = "$packageName.intent.action.PROFILE_LOADED"
    val ACTION_PROFILE_LOAD_FAILED = "$packageName.intent.action.PROFILE_LOAD_FAILED"
    val ACTION_OVERRIDE_CHANGED = "$packageName.intent.action.OVERRIDE_CHANGED"
    val ACTION_PRIVACY_NOTIFICATION_CHANGED =
        "$packageName.intent.action.PRIVACY_NOTIFICATION_CHANGED"
    val ACTION_KILL_SWITCH_RECOVER =
        "$packageName.intent.action.KILL_SWITCH_RECOVER"
    val ACTION_KILL_SWITCH_CHANGED =
        "$packageName.intent.action.KILL_SWITCH_CHANGED"
    val ACTION_LANGUAGE_CHANGED =
        "$packageName.intent.action.LANGUAGE_CHANGED"

    const val EXTRA_LANGUAGE = "language"

    const val EXTRA_STOP_REASON = "stop_reason"
    const val EXTRA_UUID = "uuid"
    const val EXTRA_FAIL_REASON = "fail_reason"
    const val EXTRA_PRUNE_MESSAGE = "prune_message"
}