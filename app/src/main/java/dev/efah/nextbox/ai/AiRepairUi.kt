package dev.efah.nextbox.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.efah.nextbox.ui.BtnKind
import dev.efah.nextbox.ui.NbAlertDialog
import dev.efah.nextbox.ui.NbButton
import dev.efah.nextbox.ui.NbCard
import dev.efah.nextbox.ui.NbSwitch
import dev.efah.nextbox.ui.theme.Nb
import java.util.Calendar

private val RepairGold = Color(0xFFD4A24E) // momoBox warm gold brand

/** D组 UI (1.2.0): pure presentation, callbacks only.
 * No store / network / key access here; the integrator owns all state.
 * Primary text is plain Chinese; technical fields live only in the
 * collapsed, redacted detail area of a diagnosis card. */

// ---------------------------------------------------------------- status bar

/** One-line human status under the chat, e.g. 「直连不通，已自动尝试代理」. */
@Composable
fun RepairStatusBar(message: String, onDismiss: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .background(Nb.c.card)
            .border(1.dp, RepairGold.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).clip(RoundedCornerShape(999.dp)).background(RepairGold))
        Text(message, color = Nb.c.text, fontSize = 13.5.sp, lineHeight = 19.sp,
            modifier = Modifier.weight(1f))
        NbButton("知道了", onDismiss, kind = BtnKind.Text)
    }
}

// ------------------------------------------------------- first-repair prompt

/**
 * Asked only once, on the first fixable failure. Any close (back / tap
 * outside) counts as declining, so the caller can record "already asked"
 * and never nag again; it can still be turned on later in settings.
 */
@Composable
fun FirstRepairPromptDialog(onEnable: () -> Unit, onDecline: () -> Unit) {
    NbAlertDialog(
        onDismissRequest = onDecline,
        title = { Text("这次的问题我能试着修") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("开启自动修复后，聊天出问题时我会先自己处理，修不好再告诉你。",
                    color = Nb.c.text, fontSize = 14.sp, lineHeight = 20.sp)
                CanCannotList()
                Text("随时可以在设置里关掉。关掉后只说明问题，不改任何设置。",
                    color = Nb.c.muted, fontSize = 13.sp, lineHeight = 19.sp)
            }
        },
        dismissButton = { NbButton("不用了", { close { onDecline() } }, kind = BtnKind.Secondary) },
        confirmButton = { NbButton("开启自动修复", { close { onEnable() } }) },
    )
}

/** Shared 「我可以 / 我不会」 scope, in plain words. */
@Composable
private fun CanCannotList() {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("我可以：", color = Nb.c.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        listOf(
            "直连不通时，这一次自动换线路重试",
            "适当调长等待时间",
            "模型不可用时，列出可选模型给你选",
        ).forEach { Text("· $it", color = Nb.c.text, fontSize = 14.sp, lineHeight = 20.sp) }
        Spacer(Modifier.height(4.dp))
        Text("我不会：", color = Nb.c.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        listOf(
            "改你的 Key、节点、订阅和分流",
            "没经你同意就换模型",
            "重复发送可能已经收费的请求",
        ).forEach { Text("· $it", color = Nb.c.text, fontSize = 14.sp, lineHeight = 20.sp) }
    }
}

// ------------------------------------------------------------------ settings

/**
 * Auto-repair settings block. [promptDeclined] means the one-time prompt
 * was already declined, so we say it can be turned on here instead of
 * ever prompting again.
 */
@Composable
fun AutoRepairSettingsSection(
    enabled: Boolean,
    promptDeclined: Boolean,
    onToggle: (Boolean) -> Unit,
    onClearDiag: () -> Unit,
) {
    var confirmClear by remember { mutableStateOf(false) }
    NbCard(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("自动修复", color = Nb.c.text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text("聊天出问题时，我先自己试着修，修不好再告诉你。",
                color = Nb.c.muted, fontSize = 13.sp, lineHeight = 19.sp)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(if (enabled) "已开启" else "已关闭", color = Nb.c.text, fontSize = 14.5.sp)
                    Text(
                        if (enabled) "出问题时会先按下面的范围自己处理"
                        else "只说明问题，不改任何设置",
                        color = Nb.c.muted, fontSize = 13.sp, lineHeight = 19.sp)
                }
                NbSwitch(enabled, onToggle)
            }
            if (!enabled && promptDeclined) {
                Text("你之前选了不用，所以不会再弹窗问你。想用的话，在这里打开就行。",
                    color = Nb.c.muted, fontSize = 13.sp, lineHeight = 19.sp)
            }
            CanCannotList()
            Text("直连时，你的网络能看到要连接的服务商域名；介意的话，可以把线路设为总是走代理。",
                color = Nb.c.muted, fontSize = 12.5.sp, lineHeight = 18.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                NbButton("清空诊断记录", { confirmClear = true }, kind = BtnKind.Text)
            }
        }
    }
    if (confirmClear) ClearDiagDialog(
        count = null,
        onConfirm = { confirmClear = false; onClearDiag() },
        onDismiss = { confirmClear = false },
    )
}

@Composable
private fun ClearDiagDialog(count: Int?, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    NbAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("清空诊断记录？") },
        text = {
            Text(
                "将删除这台手机上保存的全部诊断记录" +
                    (count?.let { "（共 $it 条）" } ?: "") +
                    "，删了不能恢复。你的 Key、模型和聊天记录不受影响。",
                color = Nb.c.text, fontSize = 14.sp, lineHeight = 20.sp)
        },
        dismissButton = { NbButton("取消", { close { onDismiss() } }, kind = BtnKind.Secondary) },
        confirmButton = { NbButton("清空", { close { onConfirm() } }, kind = BtnKind.Danger) },
    )
}

// ------------------------------------------------------------- model replace

/**
 * The user always picks; nothing switches silently. Price is shown as
 * given by [ModelOption.priceNote] (「价格未知」when unknown), never guessed.
 */
@Composable
fun ModelReplaceDialog(
    current: String,
    options: List<ModelOption>,
    onPick: (ModelOption) -> Unit,
    onDismiss: () -> Unit,
) {
    NbAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("换一个模型试试？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("现在用的「$current」暂时不可用。下面是服务商那边能选的模型，你点哪个就换哪个，不点就不换。",
                    color = Nb.c.text, fontSize = 14.sp, lineHeight = 20.sp)
                if (options.isEmpty()) {
                    Text("这次没拿到可选的模型，没法自动列出来。你可以稍后再试，或在模型管理里手动改。",
                        color = Nb.c.muted, fontSize = 13.5.sp, lineHeight = 20.sp)
                } else {
                    Column(
                        Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        options.forEach { opt ->
                            val isCurrent = opt.id == current
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Nb.c.card)
                                    .border(1.dp,
                                        if (isCurrent) RepairGold.copy(alpha = 0.55f) else Nb.c.cardBorder,
                                        RoundedCornerShape(14.dp))
                                    .clickable(enabled = !isCurrent) { onPick(opt) }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(opt.id, color = Nb.c.text, fontSize = 14.5.sp)
                                    Text(opt.priceNote.ifBlank { "价格未知" },
                                        color = Nb.c.muted, fontSize = 12.5.sp)
                                }
                                if (isCurrent) Text("现在用的", color = RepairGold, fontSize = 12.5.sp)
                            }
                        }
                    }
                    Text("价格以服务商为准，标「价格未知」的是这次没查到，不代表免费。",
                        color = Nb.c.muted, fontSize = 12.5.sp, lineHeight = 18.sp)
                }
            }
        },
        dismissButton = { NbButton("先不换", { close { onDismiss() } }, kind = BtnKind.Secondary) },
        confirmButton = { NbButton("关闭", { close { onDismiss() } }) },
    )
}

// ------------------------------------------------------------ diagnosis list

/** Human cards, newest first as given; empty state when there is nothing. */
@Composable
fun DiagRecordsSection(records: List<DiagRecord>, onClear: () -> Unit) {
    var confirmClear by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("诊断记录", color = Nb.c.text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text("只保存在这台手机上 · 最多 7 天 / 100 条",
                    color = Nb.c.muted, fontSize = 12.5.sp)
            }
            if (records.isNotEmpty()) {
                NbButton("清空", { confirmClear = true }, kind = BtnKind.Text)
            }
        }
        if (records.isEmpty()) {
            NbCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("✦", color = RepairGold, fontSize = 28.sp)
                    Text("还没有诊断记录", color = Nb.c.text, fontWeight = FontWeight.SemiBold)
                    Text("聊天遇到问题时，这里会留下说明，只保存在这台手机上。",
                        color = Nb.c.muted, fontSize = 13.sp, lineHeight = 19.sp)
                }
            }
        } else {
            records.forEach { DiagRecordCard(it) }
        }
    }
    if (confirmClear) ClearDiagDialog(
        count = records.size,
        onConfirm = { confirmClear = false; onClear() },
        onDismiss = { confirmClear = false },
    )
}

@Composable
private fun DiagRecordCard(record: DiagRecord) {
    var expanded by remember(record.id) { mutableStateOf(false) }
    val recovered = listOf("已恢复", "可以继续", "成功").any { record.outcome.contains(it) }
    NbCard(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Colour never stands alone: the result text below says it too.
                Box(Modifier.size(8.dp).clip(RoundedCornerShape(999.dp))
                    .background(if (recovered) RepairGold else Nb.c.muted))
                Text("${humanTime(record.atMs)}  ${humanCategory(record.category)}",
                    color = Nb.c.text, fontSize = 14.5.sp, lineHeight = 20.sp)
            }
            Text("结果：${record.outcome.ifBlank { humanAction(record.action) }}",
                color = Nb.c.muted, fontSize = 13.5.sp, lineHeight = 20.sp)
            if (record.outcome.isNotBlank()) {
                Text(humanAction(record.action), color = Nb.c.muted, fontSize = 13.sp)
            }
            Text(if (expanded) "收起技术细节 ▴" else "技术细节（已脱敏）▾",
                color = Nb.c.muted, fontSize = 12.5.sp,
                modifier = Modifier.heightIn(min = 48.dp)
                    .clickable { expanded = !expanded }
                    .padding(vertical = 12.dp))
            if (expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("出问题的一步：${humanStage(record.stage)}",
                        color = Nb.c.muted, fontSize = 12.5.sp)
                    record.httpStatus?.let {
                        Text("服务商回的状态码：$it", color = Nb.c.muted, fontSize = 12.5.sp)
                    }
                    Text("实际线路：${humanRoute(record.route)}",
                        color = Nb.c.muted, fontSize = 12.5.sp)
                    if (record.elapsedMs > 0) {
                        Text("等了约 ${"%.1f".format(record.elapsedMs / 1000.0)} 秒",
                            color = Nb.c.muted, fontSize = 12.5.sp)
                    }
                    if (record.detailRedacted.isNotBlank()) {
                        Text("服务商返回（仅供参考）：${record.detailRedacted}",
                            color = Nb.c.muted, fontSize = 12.5.sp, lineHeight = 18.sp)
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------- human wording

private fun humanCategory(c: FaultCategory): String = when (c) {
    FaultCategory.CONFIG_INVALID -> "配置好像不对"
    FaultCategory.MODEL_NOT_FOUND -> "这个模型找不到"
    FaultCategory.MODEL_UNAVAILABLE -> "这个模型暂时不可用"
    FaultCategory.KEY_INVALID -> "保存的 Key 不对"
    FaultCategory.PERMISSION_DENIED -> "服务商不允许这次请求"
    FaultCategory.QUOTA_EXCEEDED -> "额度用完了"
    FaultCategory.REGION_BLOCKED -> "这个地区暂时用不了"
    FaultCategory.RATE_LIMITED -> "服务商正在排队"
    FaultCategory.PROVIDER_ERROR -> "服务商暂时出问题了"
    FaultCategory.REQUEST_INVALID -> "这次请求没发对"
    FaultCategory.DNS_FAIL -> "找不到服务商的地址"
    FaultCategory.CONNECT_FAIL -> "连不上服务商"
    FaultCategory.TLS_FAIL -> "和服务商的安全连接没建起来"
    FaultCategory.TIMEOUT -> "等太久没回复"
    FaultCategory.STREAM_INTERRUPTED -> "回复中途断了，已保留收到的部分"
    FaultCategory.CANCELLED -> "你取消了这次请求"
    FaultCategory.UNKNOWN -> "出了点问题"
}

private fun humanAction(a: RepairActionType?): String = when (a) {
    RepairActionType.TEMP_ROUTE_PROXY -> "这一次换了条线路重试"
    RepairActionType.ADJUST_TIMEOUT -> "调长了等待时间"
    RepairActionType.SUGGEST_MODEL_CHANGE -> "等你选择其他模型"
    RepairActionType.SET_PERMANENT_ROUTE -> "改了长期线路设置"
    RepairActionType.NONE, null -> "本次未改动任何设置"
}

private fun humanStage(s: FaultStage): String = when (s) {
    FaultStage.DNS -> "找服务商地址"
    FaultStage.CONNECT -> "连接服务商"
    FaultStage.TLS -> "建安全连接"
    FaultStage.WAIT_FIRST_BYTE -> "等服务商回复"
    FaultStage.STREAMING -> "接收回复中"
    FaultStage.HTTP -> "服务商已回复"
    FaultStage.CONFIG -> "本地检查配置"
    FaultStage.UNKNOWN -> "不确定"
}

private fun humanRoute(route: String): String {
    val r = route.lowercase()
    return when {
        "proxy" in r && "direct" in r -> "直连不通后自动换了线路"
        "proxy" in r -> "走代理"
        "direct" in r -> "直连"
        else -> "不确定"
    }
}

private fun humanTime(atMs: Long): String {
    if (atMs <= 0) return "时间不确定"
    val cal = Calendar.getInstance().apply { timeInMillis = atMs }
    val now = Calendar.getInstance()
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    fun sameDay(a: Calendar, b: Calendar) =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    val day = when {
        sameDay(cal, now) -> "今天"
        sameDay(cal, yesterday) -> "昨天"
        else -> "${cal.get(Calendar.MONTH) + 1}月${cal.get(Calendar.DAY_OF_MONTH)}日"
    }
    return "%s %02d:%02d".format(day, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
}
