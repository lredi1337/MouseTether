package com.mousetether.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mousetether.app.R
import com.mousetether.app.Settings
import com.mousetether.app.net.Discovery
import com.mousetether.app.net.Remote
import com.mousetether.app.net.ServerInfo
import kotlinx.coroutines.delay

/** Список компьютеров: найденные в сети и добавленные вручную. */
@Composable
fun ServersScreen(settings: Settings, autoConnect: Boolean, onAutoConnected: () -> Unit, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val state by Remote.state.collectAsState()
    var found by remember { mutableStateOf<List<ServerInfo>>(emptyList()) }
    var manual by remember { mutableStateOf(settings.manualServers) }
    var showAdd by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            val r = Discovery.scan(context, settings.discoveryPort)
            found = r
            scanned = true
            if (autoConnect && Remote.state.value is Remote.State.Idle) {
                val last = settings.lastServerKey
                val target = r.firstOrNull { it.key == last } ?: r.singleOrNull()?.takeIf { last == null }
                if (target != null) { onAutoConnected(); Remote.connect(settings, target) }
            }
            delay(1500)
        }
    }

    val all = found + manual.filter { m -> found.none { it.key == m.key || (m.id.isNotEmpty() && it.id == m.id) } }

    Column(Modifier.fillMaxSize().background(Ar.Bg).systemBarsPadding().padding(horizontal = 18.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(buildTitle(), fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Text("мышь и клавиатура для компьютера", color = Ar.Dim, fontSize = 13.sp)
            }
            IconButton(onClick = onOpenSettings) { Icon(Icons.Filled.Settings, "Настройки", tint = Ar.Dim) }
        }

        // состояние подключения
        when (val st = state) {
            is Remote.State.Connecting -> StatusCard(true, "Подключаемся к ${st.server.name}…", st.server.key)
            is Remote.State.Pending -> StatusCard(true, "Подтвердите на компьютере",
                "На экране ${st.server.name} появилось окно — нажмите «Разрешить». Это нужно один раз.")
            is Remote.State.Failed -> StatusCard(false, st.message, "Нажмите на компьютер в списке, чтобы попробовать снова.")
            else -> {}
        }

        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Компьютеры", Modifier.weight(1f))
            if (!scanned || all.isEmpty()) CircularProgressIndicator(Modifier.size(14.dp), color = Ar.Dim, strokeWidth = 2.dp)
        }
        Spacer(Modifier.height(8.dp))

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(all, key = { it.key }) { s ->
                ServerRow(s, busy = (state as? Remote.State.Connecting)?.server?.key == s.key,
                    onClick = { Remote.connect(settings, s) },
                    onRemove = if (s.source == ServerInfo.Source.Manual) ({ settings.removeManual(s.key); manual = settings.manualServers }) else null)
            }
            if (all.isEmpty()) item {
                ArCard {
                    Text("Ищем компьютер…", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "1. Запустите MouseTether.exe на компьютере.\n" +
                            "2. Телефон и компьютер должны быть в одной сети Wi-Fi (или телефон раздаёт интернет по USB).\n" +
                            "3. Самый быстрый способ — в программе на ПК нажмите «QR-код для телефона» и наведите на него камеру.",
                        color = Ar.Dim, fontSize = 13.5.sp, lineHeight = 20.sp,
                    )
                }
            }
        }

        Button(
            onClick = { showAdd = true },
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp).height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Ar.Card2, contentColor = Ar.Text),
        ) {
            Icon(Icons.Filled.Add, null, modifier = Modifier.size(20.dp))
            Text("Добавить по IP-адресу", modifier = Modifier.padding(start = 8.dp))
        }
    }

    if (showAdd) AddServerDialog(settings.port, onDismiss = { showAdd = false }) { host, port ->
        val s = ServerInfo(host, host, port, source = ServerInfo.Source.Manual)
        settings.addManual(s)
        manual = settings.manualServers
        showAdd = false
        Remote.connect(settings, s)
    }
}

private fun buildTitle() = androidx.compose.ui.text.buildAnnotatedString {
    append("Mouse")
    pushStyle(androidx.compose.ui.text.SpanStyle(color = Ar.RedHi))
    append("Tether")
    pop()
}

@Composable
private fun StatusCard(progress: Boolean, title: String, sub: String) {
    Spacer(Modifier.height(12.dp))
    ArCard(color = if (progress) Ar.Card else Ar.RedSoft, border = if (progress) Ar.Line else Ar.RedDeep) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (progress) CircularProgressIndicator(Modifier.size(20.dp), color = Ar.Red, strokeWidth = 2.5.dp)
            Column(Modifier.padding(start = if (progress) 14.dp else 0.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(sub, color = Ar.Dim, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
    }
}

@Composable
private fun ServerRow(s: ServerInfo, busy: Boolean, onClick: () -> Unit, onRemove: (() -> Unit)?) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(Ar.Card).border(1.dp, Ar.Line, shape).clickable(onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconBadge(if (s.source == ServerInfo.Source.Tether) R.drawable.ic_cable else R.drawable.ic_pc, Ar.RedHi)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(s.name, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(s.key, color = Ar.Dim, fontSize = 12.5.sp)
                when (s.source) {
                    ServerInfo.Source.Tether -> { Spacer(Modifier.size(8.dp)); Chip("USB-модем", Ar.Green) }
                    ServerInfo.Source.Manual -> { Spacer(Modifier.size(8.dp)); Chip("вручную", Ar.Dim) }
                    else -> {}
                }
            }
        }
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Ar.Red, strokeWidth = 2.5.dp)
        else if (onRemove != null) IconButton(onClick = onRemove) { Icon(Icons.Filled.Close, "Удалить", tint = Ar.Dim) }
        else Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(Ar.Green))
    }
}

@Composable
private fun AddServerDialog(defaultPort: Int, onDismiss: () -> Unit, onAdd: (String, Int) -> Unit) {
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf(defaultPort.toString()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ar.Card,
        title = { Text("Компьютер по адресу") },
        text = {
            Column {
                Text("IP-адрес и порт видны в программе на ПК, в левой панели.", color = Ar.Dim, fontSize = 13.sp)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(host, { host = it.trim() }, label = { Text("IP-адрес") }, singleLine = true,
                    placeholder = { Text("192.168.1.5") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Порт") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
        },
        confirmButton = {
            TextButton(enabled = host.isNotEmpty() && port.toIntOrNull() in 1..65535, onClick = {
                // поддержка «ip:порт» в одном поле
                val h = host.substringBefore(':')
                val p = host.substringAfter(':', "").toIntOrNull() ?: port.toInt()
                onAdd(h, p)
            }) { Text("Подключиться") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
