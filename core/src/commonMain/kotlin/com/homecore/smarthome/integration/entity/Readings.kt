package com.homecore.smarthome.integration.entity

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round

/** One decimal place (temperatures and similar readings). */
fun round1(d: Double): Double = round(d * 10) / 10

/** A sensor reading as the state string shows it: whole numbers without a fraction, others to two decimals. */
fun formatReading(d: Double): String =
    if (d == floor(d) && abs(d) < 1e15) d.toLong().toString() else (round(d * 100) / 100).toString()
