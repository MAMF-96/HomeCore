package com.homecore.smarthome.model

/** Cameras live in their own tab: every smart-home list (Home, Devices, scenes, automations, voice, energy) uses these. */
val SmartDevice.isCamera: Boolean get() = type == DeviceType.CAMERA

/** Everything that is not a camera. */
fun List<SmartDevice>.smartHomeOnly(): List<SmartDevice> = filterNot { it.isCamera }

/** Only the cameras, in their original order. */
fun List<SmartDevice>.camerasOnly(): List<SmartDevice> = filter { it.isCamera }

/** Cameras that answer right now. */
fun List<SmartDevice>.onlineCameraCount(): Int = count { it.isCamera && it.isOnline }
