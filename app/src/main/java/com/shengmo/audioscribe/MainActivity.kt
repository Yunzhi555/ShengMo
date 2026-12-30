package com.shengmo.audioscribe

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.shengmo.audioscribe.ui.AppRoot
import com.shengmo.audioscribe.ui.theme.ShengMoTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            ShengMoTheme {
                AppRoot()
            }
        }
    }
}
