@file:OptIn(ExperimentalMaterial3Api::class)

package com.wavevpn.app.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.parser.CustomDnsParser
import com.wavevpn.app.ui.theme.WaveOrganicShapes

@Composable
internal fun CreateCustomDnsSheet(
    onCreate: (rawAddress: String, customName: String, onResult: (Result<ServerNode>) -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var addressInput by rememberSaveable { mutableStateOf("") }
    var nameInput by rememberSaveable { mutableStateOf("") }
    var isSaving by remember { mutableStateOf(false) }
    var submitError by remember { mutableStateOf<String?>(null) }

    val parsedPreview = remember(addressInput) {
        if (addressInput.isBlank()) null else CustomDnsParser.parse(addressInput)
    }
    val canSubmit = parsedPreview?.isSuccess == true && !isSaving

    fun submit() {
        if (!canSubmit) return
        isSaving = true
        submitError = null
        onCreate(addressInput.trim(), nameInput.trim()) { result ->
            isSaving = false
            result.fold(
                onSuccess = { onDismiss() },
                onFailure = { err ->
                    submitError = err.localizedMessage ?: "Не удалось создать DNS-сервер"
                }
            )
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isSaving) onDismiss() },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 22.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = WaveOrganicShapes.Squircle,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Dns,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Создать сервер DNS",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Работает только DNS через VPN-туннель",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            OutlinedTextField(
                value = addressInput,
                onValueChange = {
                    addressInput = it
                    submitError = null
                },
                label = { Text("Адрес DNS (домен или IP)") },
                placeholder = { Text("d.webshiftvpn.ru или 1.1.1.1") },
                isError = parsedPreview?.isFailure == true,
                supportingText = {
                    when {
                        parsedPreview == null -> Text(
                            text = "Примеры: d.webshiftvpn.ru • 1.1.1.1 • 94.140.14.14 • tls://... • https://..."
                        )
                        parsedPreview.isSuccess -> {
                            val info = parsedPreview.getOrNull()!!
                            Text(
                                text = "Определено: ${info.transport.hintLabel}",
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        else -> Text(
                            text = parsedPreview.exceptionOrNull()?.localizedMessage
                                ?: "Некорректный адрес DNS",
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next
                ),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("custom_dns_address_input")
            )

            OutlinedTextField(
                value = nameInput,
                onValueChange = { nameInput = it },
                label = { Text("Название (необязательно)") },
                placeholder = { Text("Например: WebShift DNS") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("custom_dns_name_input")
            )

            submitError?.let { err ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }

            Button(
                onClick = ::submit,
                enabled = canSubmit,
                shape = WaveOrganicShapes.OrganicPill,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("custom_dns_create_submit_button")
            ) {
                if (isSaving) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.onPrimary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Сохраняем…")
                } else {
                    Text(
                        text = "Создать сервер DNS",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }
    }
}
