package com.siam.dmiatrl2

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.siam.dmiatrl2.core.telemetry.ScannerIpcContract
import com.siam.dmiatrl2.ui.theme.DMIATRL2Theme

/**
 * Minimal Part 0 bootstrap host. Chart UI and Rule Studio UI are intentionally deferred
 * until Part 0 architecture and IPC contract review is approved.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DMIATRL2Theme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    BootstrapPlaceholder(modifier = Modifier.padding(innerPadding))
                }
            }
        }
    }
}

@Composable
private fun BootstrapPlaceholder(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "DMIATRL2",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Dynamic Market Interaction and Telemetry Research Lab",
            style = MaterialTheme.typography.bodyMedium
        )
        Text(
            text = "Part 0 Bootstrap · IPC Authority: ${ScannerIpcContract.AUTHORITY}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = "Chart & Rule Studio UI pending Part 0 review.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
