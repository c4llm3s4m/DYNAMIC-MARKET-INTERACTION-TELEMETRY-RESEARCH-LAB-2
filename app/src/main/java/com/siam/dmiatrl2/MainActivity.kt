package com.siam.dmiatrl2

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.siam.dmiatrl2.ui.chart.ChartScreen
import com.siam.dmiatrl2.ui.chart.ChartViewModel
import com.siam.dmiatrl2.ui.theme.DMIATRL2Theme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DMIATRL2Theme(darkTheme = true, dynamicColor = false) {
                val chartViewModel: ChartViewModel = viewModel()
                ChartScreen(viewModel = chartViewModel)
            }
        }
    }
}
