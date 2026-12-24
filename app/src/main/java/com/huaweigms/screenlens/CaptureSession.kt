package com.huaweigms.screenlens

import android.content.Intent

object CaptureSession {
    var resultCode: Int = -1
    var data: Intent? = null
    var width: Int = 1080
    var height: Int = 2400
    var densityDpi: Int = 440
    var onCaptured: ((String) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
}
