package com.lagradost.cloudstream3.utils

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeyClass
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKeyClass
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.reflect.KClass
import kotlin.reflect.KProperty

class AccountPreferenceDelegate<T : Any>(
    val key: String, val default: T
) {
    private val klass: KClass<out T> = default::class
    private val realKey get() = "${DataStoreHelper.currentAccount}/$key"
    operator fun getValue(self: Any?, property: KProperty<*>) =
        getKeyClass(realKey, klass.java) ?: default

    operator fun setValue(self: Any?, property: KProperty<*>, t: T?) {
        if (t == null) removeKey(realKey) else setKeyClass(realKey, t)
    }
}

object DataStoreHelper {
    const val TAG = "data_store_helper"
    const val currentAccount: String = "0"

    var currentHomePage: String?
        get() = getKey<String>("$currentAccount/$USER_SELECTED_HOMEPAGE_API")
        set(value) {
            val key = "$currentAccount/$USER_SELECTED_HOMEPAGE_API"
            if (value == null) removeKey(key) else setKey(key, value)
        }

    var playBackSpeed: Float by AccountPreferenceDelegate("playback_speed", 1.0f)
    var resizeMode: Int by AccountPreferenceDelegate("resize_mode", 0)

    private const val LIVE_FAVOURITES_KEY = "live_favourite_channels"

    var favouriteChannelUrls: Set<String>
        get() = getKey<Set<String>>("$currentAccount/$LIVE_FAVOURITES_KEY") ?: emptySet()
        set(value) {
            setKey("$currentAccount/$LIVE_FAVOURITES_KEY", value)
        }

    @Serializable
    data class PosDur(
        @JsonProperty("position") @SerialName("position") val position: Long,
        @JsonProperty("duration") @SerialName("duration") val duration: Long
    )

    fun PosDur.fixVisual(): PosDur {
        if (duration <= 0) return PosDur(0, duration)
        val percentage = position * 100 / duration
        if (percentage in 0..1) return PosDur(0, duration)
        if (percentage in 99..100) return PosDur(duration, duration)
        return this
    }
}
