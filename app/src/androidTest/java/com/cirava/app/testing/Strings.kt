package com.cirava.app.testing

import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.resolve

/** What a person reads on this device: [UiText] resolved against the app's own resources and locale. */
fun UiText.str(): String = resolve(InstrumentationRegistry.getInstrumentation().targetContext)
