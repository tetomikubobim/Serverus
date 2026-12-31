package com.serverus.core

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * USB 로 꽂은 외장 DAC.
 * setPreferredMixerAttributes 로 출력 형식을 직접 정하지 말 것. 안드로이드 14 태블릿(TB331FC)에서 부를 때마다 시스템의 형식 목록이 불어나다가 고장 난다.
 */
object Dac {
    private val usb = setOf(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE)
    fun on(c: Context) = Core.flag("dac", true) && c.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in usb }
}
