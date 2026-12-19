package com.hexadecinull.vineos.ui.screens

import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.hexadecinull.vineos.data.models.VMInstance
import com.hexadecinull.vineos.domain.apk.InstanceApkQueueSummary
import com.hexadecinull.vineos.domain.apk.ParsedApkMetadata
import com.hexadecinull.vineos.ui.components.InstanceApkInstallDialog
import com.hexadecinull.vineos.ui.components.InstanceCard
import com.hexadecinull.vineos.ui.viewmodel.ApkInstallDialogState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    instances: List<VMInstance>,
    onLaunchInstance: (VMInstance) -> Unit,
    onPauseInstance: (VMInstance) -> Unit = {},
    onResumeInstance: (VMInstance) -> Unit = onLaunchInstance,
    onStopInstance: (VMInstance) -> Unit,
    onCardClick: (VMInstance) -> Unit,
    onInstanceDetail: (VMInstance) -> Unit,
    onDeleteInstance: (VMInstance) -> Unit,
    onCreateInstance: () -> Unit,
    apkQueues: Map<String, InstanceApkQueueSummary> = emptyMap(),
    apkDialogState: ApkInstallDialogState? = null,
    snackbarMessage: String? = null,
    onSnackbarShown: () -> Unit = {},
    onOpenApkDialog: (VMInstance) -> Unit = {},
    onDismissApkDialog: () -> Unit = {},
    onPickApks: (List<Uri>) -> Unit = {},
    onRemoveSelectedApk: (ParsedApkMetadata) -> Unit = {},
    onConfirmInstallOrEnqueue: (VMInstance) -> Unit = {},
    onRemoveQueuedEntry: (VMInstance, String) -> Unit = { _, _ -> },
    onRetryFailedEntry: (VMInstance, String) -> Unit = { _, _ -> },
    onClearFinishedQueue: (VMInstance) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(snackbarMessage) {
        val msg = snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short)
        onSnackbarShown()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Instances") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(3.dp),
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onCreateInstance,
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("New Instance") },
            )
        },
        modifier = modifier,
    ) { innerPadding ->
        AnimatedContent(
            targetState = instances.isEmpty(),
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "homeContent",
        ) { isEmpty ->
            if (isEmpty) {
                HomeEmptyState(
                    onCreateInstance = onCreateInstance,
                    modifier = Modifier.fillMaxSize().padding(innerPadding),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(innerPadding),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 8.dp,
                        bottom = 88.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(items = instances, key = { it.id }) { instance ->
                        InstanceCard(
                            instance = instance,
                            onLaunchClick = onLaunchInstance,
                            onPauseClick = onPauseInstance,
                            onResumeClick = onResumeInstance,
                            onStopClick = onStopInstance,
                            onCardClick = onCardClick,
                            onDetailsClick = onInstanceDetail,
                            onDeleteClick = onDeleteInstance,
                            apkQueueSummary = apkQueues[instance.id] ?: InstanceApkQueueSummary(),
                            onInstallApkClick = onOpenApkDialog,
                        )
                    }
                }
            }
        }
    }

    if (apkDialogState != null) {
        val target = instances.firstOrNull { it.id == apkDialogState.instanceId }
        if (target != null) {
            InstanceApkInstallDialog(
                instance = target,
                queueSummary = apkQueues[target.id] ?: InstanceApkQueueSummary(),
                dialogState = apkDialogState,
                onDismiss = onDismissApkDialog,
                onPickApks = onPickApks,
                onRemoveSelectedApk = onRemoveSelectedApk,
                onConfirmInstallOrEnqueue = { onConfirmInstallOrEnqueue(target) },
                onRemoveQueuedEntry = { entryId -> onRemoveQueuedEntry(target, entryId) },
                onRetryFailedEntry = { entryId -> onRetryFailedEntry(target, entryId) },
                onClearFinishedQueue = { onClearFinishedQueue(target) },
            )
        }
    }
}

@Composable
private fun HomeEmptyState(onCreateInstance: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Outlined.PhoneAndroid,
            contentDescription = null,
            modifier = Modifier.size(80.dp),
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
        )
        Spacer(Modifier.height(20.dp))
        Text(
            text = "No instances yet",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Download a ROM image first, then create an Android instance to run.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onCreateInstance) {
            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Browse ROMs")
        }
    }
}
