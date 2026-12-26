package com.siam.dmiatrl2

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import com.siam.dmiatrl2.ui.chart.ChartScreen
import com.siam.dmiatrl2.ui.chart.ChartViewModel
import com.siam.dmiatrl2.ui.rules.RuleStudioSheet
import com.siam.dmiatrl2.ui.rules.RuleStudioViewModel
import com.siam.dmiatrl2.ui.theme.DMIATRL2Theme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContent {
            DMIATRL2Theme(darkTheme = true, dynamicColor = false) {
                val chartViewModel: ChartViewModel = viewModel()
                val ruleStudioViewModel: RuleStudioViewModel = viewModel()
                val studioState by ruleStudioViewModel.uiState.collectAsStateWithLifecycle()
                var showRuleStudio by remember { mutableStateOf(false) }

                LaunchedEffect(chartViewModel, ruleStudioViewModel) {
                    chartViewModel.externalLocalSnapshotProvider = { sym, tf ->
                        ruleStudioViewModel.latestLocalSnapshotFor(sym, tf)
                    }
                    chartViewModel.externalPersistedSnapshotProvider = { sym, tf, barCloseMs ->
                        ruleStudioViewModel.findPersistedSnapshotForBar(sym, tf, barCloseMs)
                    }
                    chartViewModel.onUniverseUpdated = { snap ->
                        ruleStudioViewModel.syncUniverseFromChart(snap)
                    }
                    ruleStudioViewModel.onUniverseRefreshed = { snap ->
                        chartViewModel.syncUniverseFromStudio(snap)
                    }
                }

                ChartScreen(
                    viewModel = chartViewModel,
                    schedulerState = studioState.scheduler,
                    onOpenRuleStudio = { seedSnapshot: TelemetrySnapshot?, seedSymbol: String?, seedTf: ChartTimeframe? ->
                        if (seedSnapshot != null) {
                            ruleStudioViewModel.seedMethod3FromSnapshot(seedSnapshot)
                        } else if (seedSymbol != null && seedTf != null) {
                            ruleStudioViewModel.openForContext(seedSymbol, seedTf)
                        }
                        showRuleStudio = true
                    }
                )

                if (showRuleStudio) {
                    RuleStudioSheet(
                        viewModel = ruleStudioViewModel,
                        onDismiss = { showRuleStudio = false },
                        onJumpToChartMatch = { sym, tf, barOpenMs ->
                            showRuleStudio = false
                            chartViewModel.jumpToObservation(sym, tf, barOpenMs)
                        }
                    )
                }
            }
        }
    }
}
