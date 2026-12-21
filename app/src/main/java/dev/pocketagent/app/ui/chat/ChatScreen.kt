package dev.pocketagent.app.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Pending
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.pocketagent.app.core.agent.PendingPermission
import dev.pocketagent.app.core.agent.PermissionDecision
import dev.pocketagent.app.core.agent.RunPhase
import dev.pocketagent.app.core.tools.RiskLevel
import dev.pocketagent.app.data.model.ChatMessage
import dev.pocketagent.app.data.model.MessagePart
import dev.pocketagent.app.data.model.MessageRole
import dev.pocketagent.app.data.model.ToolStatus
import dev.pocketagent.app.ui.common.EmptyState
import dev.pocketagent.app.ui.common.ErrorBanner
import dev.pocketagent.app.ui.common.LoadingScreen
import dev.pocketagent.app.ui.common.StatusDot
import dev.pocketagent.app.ui.rememberAppContainer

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    sessionId: String,
    onBack: () -> Unit,
) {
    val container = rememberAppContainer()
    val vm: ChatViewModel = viewModel(
        key = "chat-$sessionId",
        factory = viewModelFactory {
            initializer {
                ChatViewModel(
                    orchestrator = container.orchestrator,
                    store = container.agentStore,
                    sessionId = sessionId,
                    appContext = container.appContext,
                )
            }
        },
    )
    val state by vm.state.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    val contentSignature = remember(state.messages) {
        var total = state.messages.size
        for (message in state.messages) {
            total += message.error?.length ?: 0
            for (part in message.parts) {
                total += when (part) {
                    is MessagePart.Text -> part.text.length
                    is MessagePart.Reasoning -> part.text.length
                    is MessagePart.Tool ->
                        part.input.length +
                            (part.output?.length ?: 0) +
                            (part.error?.length ?: 0) +
                            part.status.ordinal
                }
            }
        }
        state.messages.size to total
    }

    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            lastVisible >= info.totalItemsCount - 1
        }
    }

    LaunchedEffect(contentSignature) {
        if (state.messages.isEmpty()) return@LaunchedEffect
        val lastIsUser = state.messages.lastOrNull()?.role == MessageRole.USER
        if (atBottom || lastIsUser || state.sending) {
            // scrollToItem aligns the TOP of a long streaming message; the extra
            // scroll lands on the real end of the content.
            listState.scrollToItem(state.messages.lastIndex)
            listState.scrollBy(Float.MAX_VALUE)
        }
    }

    val statusText = when {
        state.awaitingPermission -> "aguardando permissão"
        state.busy && state.phase == RunPhase.TOOL -> "executando ferramenta…"
        state.busy -> "pensando…"
        else -> "pronto"
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = state.sessionTitle.ifBlank { "Sessão" },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StatusDot(connected = state.busy && !state.awaitingPermission)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Voltar")
                    }
                },
                actions = {
                    if (state.busy) {
                        IconButton(onClick = vm::stop) {
                            Icon(Icons.Rounded.StopCircle, contentDescription = "Parar")
                        }
                    }
                },
            )
        },
        bottomBar = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                state.permissions.forEach { pending ->
                    PermissionCard(
                        pending = pending,
                        enabled = state.replyingPermissionId == null,
                        onDecision = { decision -> vm.replyPermission(pending, decision) },
                    )
                }
                if (state.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                }
                ChatInputBar(
                    value = state.draft,
                    onValueChange = vm::updateDraft,
                    enabled = state.inputEnabled,
                    onSend = vm::send,
                )
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            state.error?.let { message ->
                ErrorBanner(
                    message = message,
                    onDismiss = vm::clearError,
                )
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.loading && state.messages.isEmpty() -> LoadingScreen()
                    state.messages.isEmpty() -> EmptyState(
                        icon = Icons.Rounded.SmartToy,
                        title = "Pronto para começar",
                        message = "Pergunte qualquer coisa. O agente trabalha na pasta configurada e pede permissão antes de gravar arquivos ou acessar a rede.",
                        modifier = Modifier.fillMaxSize(),
                    )
                    else -> LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(state.messages, key = { it.id }) { message ->
                            MessageItem(message)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageItem(message: ChatMessage) {
    when (message.role) {
        MessageRole.USER -> Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shape = RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp),
                modifier = Modifier.widthIn(max = 320.dp),
            ) {
                SelectionContainer {
                    Text(
                        text = message.plainText,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        MessageRole.ASSISTANT -> Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            message.parts.forEach { part ->
                when (part) {
                    is MessagePart.Text -> if (part.text.isNotBlank()) {
                        SelectionContainer { MarkdownText(part.text) }
                    }
                    is MessagePart.Reasoning -> if (part.text.isNotBlank()) ReasoningBlock(part.text)
                    is MessagePart.Tool -> ToolCard(part)
                }
            }
            message.error?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        MessageRole.SYSTEM -> Text(
            text = message.plainText,
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ReasoningBlock(text: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Psychology,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Raciocínio",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall,
                        fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolCard(tool: MessagePart.Tool) {
    var expanded by rememberSaveable(tool.id) { mutableStateOf(tool.status == ToolStatus.ERROR) }
    val accent = when (tool.status) {
        ToolStatus.COMPLETED -> MaterialTheme.colorScheme.primary
        ToolStatus.ERROR -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.secondary
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = toolIcon(tool.status),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = accent,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = tool.name.ifBlank { "ferramenta" },
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = toolStatusLabel(tool.status),
                    style = MaterialTheme.typography.labelSmall,
                    color = accent,
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                if (tool.input.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    SectionLabel("Entrada")
                    CodeSurface(tool.input, maxLines = 12)
                }
                if (!tool.output.isNullOrBlank()) {
                    Spacer(Modifier.height(10.dp))
                    SectionLabel("Saída")
                    CodeSurface(tool.output, maxLines = 20)
                }
                tool.error?.let { error ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun CodeSurface(text: String, maxLines: Int = 16) {
    val shown = remember(text, maxLines) {
        val lines = text.lines()
        val lineClipped = if (lines.size > maxLines) {
            lines.take(maxLines).joinToString("\n") + "\n…"
        } else {
            text
        }
        if (lineClipped.length > 6_000) lineClipped.take(6_000) + "\n…" else lineClipped
    }
    Surface(
        color = MaterialTheme.colorScheme.background,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) {
        SelectionContainer {
            Text(
                text = shown,
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(10.dp),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            )
        }
    }
}

private fun toolIcon(status: ToolStatus): ImageVector = when (status) {
    ToolStatus.STREAMING -> Icons.Rounded.Pending
    ToolStatus.RUNNING -> Icons.Rounded.Autorenew
    ToolStatus.COMPLETED -> Icons.Rounded.CheckCircle
    ToolStatus.ERROR -> Icons.Rounded.ErrorOutline
}

private fun toolStatusLabel(status: ToolStatus): String = when (status) {
    ToolStatus.STREAMING -> "recebendo"
    ToolStatus.RUNNING -> "executando"
    ToolStatus.COMPLETED -> "concluído"
    ToolStatus.ERROR -> "erro"
}

private fun riskLabel(risk: RiskLevel): String = when (risk) {
    RiskLevel.LOW -> "leitura"
    RiskLevel.WRITE -> "grava dados"
    RiskLevel.EXEC -> "executa comandos"
    RiskLevel.DEVICE -> "controla o aparelho"
}

@Composable
private fun PermissionCard(
    pending: PendingPermission,
    enabled: Boolean,
    onDecision: (PermissionDecision) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Security,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Permissão necessária",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = riskLabel(pending.riskLevel),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = pending.toolName,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
            if (pending.input.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                CodeSurface(pending.input, maxLines = 6)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { onDecision(PermissionDecision.REJECT) }, enabled = enabled) {
                    Text("Rejeitar")
                }
                TextButton(onClick = { onDecision(PermissionDecision.ALWAYS) }, enabled = enabled) {
                    Text("Sempre")
                }
                Button(
                    onClick = { onDecision(PermissionDecision.ONCE) },
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Text("Permitir")
                }
            }
        }
    }
}

@Composable
private fun ChatInputBar(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    onSend: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier.weight(1f),
                enabled = enabled,
                placeholder = { Text("Mensagem para o agente…") },
                maxLines = 6,
                shape = RoundedCornerShape(22.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
            )
            Spacer(Modifier.width(8.dp))
            FilledIconButton(
                onClick = onSend,
                enabled = enabled && value.isNotBlank(),
                modifier = Modifier.size(48.dp),
            ) {
                Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Enviar")
            }
        }
    }
}
