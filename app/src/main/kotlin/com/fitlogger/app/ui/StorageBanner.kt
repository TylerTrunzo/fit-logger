package com.fitlogger.app.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.fitlogger.app.backup.storageWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Red card while phone storage is low or almost full; checked when shown and again when [key] changes. */
@Composable
fun StorageBanner(key: Any) {
    val context = LocalContext.current
    val warning by produceState<String?>(null, key) {
        value = withContext(Dispatchers.IO) { storageWarning(context) }
    }
    warning?.let {
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ),
        ) { Text(it, Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium) }
    }
}
