// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import android.graphics.Color

/** Public, debug-only capture control. Never opens a wallet or displays any credential. */
class CaptureControlActivity:Activity() {
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        setContentView(TextView(this).apply {
            text="Capture control\nNo wallet data";textSize=24f;setTextColor(Color.BLACK)
            setBackgroundColor(Color.rgb(18,192,239));gravity=android.view.Gravity.CENTER
        })
    }
}
