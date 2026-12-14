package com.wangzan101.mika.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wangzan101.mika.R
import com.wangzan101.mika.account.AccountManager
import com.wangzan101.mika.account.AccountState
import com.wangzan101.mika.account.BindResult
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.launch

/**
 * 账号页（Laaper 新增）。
 *
 * 页面结构刻意这么排：**先把「不开账号也能用」说在最前面**，登录入口放在后面。
 * 上游 Mika 最值钱的承诺是「没有服务器、数据只在手机」，加了账号不能把这个承诺做丢。
 * 如果一进来就是大大的「登录」，等于暗示不登录是残缺的——那是背叛。
 */
@Composable
fun AccountScreen(
    account: AccountManager,
    onBack: () -> Unit,
    onOpenSubscription: () -> Unit = {},
    onOpenAuth: () -> Unit = {},
) {
    val state by account.state.collectAsStateWithLifecycle()
    val lastError by account.lastError.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var bindOpen by remember { mutableStateOf(false) }
    // 绑定提示要格式化成模板，但 onBind 是普通 lambda，拿不到 stringResource，
    // 所以在这里先取出来；直接写死中文会让英文系统上这一句变中文。
    val bindSentTemplate = stringResource(R.string.account_bind_sent)

    fun run(block: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            notice = block()
            busy = false
        }
    }

    PageScaffold(stringResource(R.string.account_title), onBack) {
        when (val s = state) {
            AccountState.Local -> LocalPanel(
                available = account.isAvailable,
                busy = busy,
                // 开启账号 → 进登录页：手机验证码是主路径，比无头无脸的匿名更有归属
                onEnable = { onOpenAuth() },
            )

            is AccountState.SignedIn -> SignedInPanel(
                state = s,
                busy = busy,
                bindOpen = bindOpen,
                onToggleBind = { bindOpen = !bindOpen },
                onBind = { email ->
                    var message: String? = null
                    run {
                        when (val r = account.bindEmail(email)) {
                            is BindResult.EmailConfirmationSent -> {
                                message = bindSentTemplate.format(r.email)
                            }
                            is BindResult.Failed -> {
                                message = r.error.userMessage()
                            }
                        }
                        message
                    }
                },
                onSignOut = {
                    run {
                        account.signOut()
                        null
                    }
                },
            )
        }

        // 失败提示：只显示一行，不弹窗。账号问题很少需要打断用户。
        val errText = notice ?: lastError?.userMessage()
        if (errText != null) {
            Spacer(Modifier.height(12.dp))
            NoticeCard(errText)
        }

        Spacer(Modifier.height(16.dp))
        GroupLabel(stringResource(R.string.account_data_title))
        GroupCard {
            ListRow(
                icon = null,
                title = if (state is AccountState.SignedIn) {
                    stringResource(R.string.account_data_cloud)
                } else {
                    stringResource(R.string.account_data_local)
                },
                subtitle = stringResource(R.string.account_data_note),
                first = true,
            )
        }

        // 订阅入口：只在账号功能可用时出现，避免给一个点不开的入口
        if (account.isAvailable) {
            Spacer(Modifier.height(16.dp))
            GroupCard {
                ListRow(
                    icon = null,
                    title = stringResource(R.string.account_subscription),
                    subtitle = stringResource(R.string.account_subscription_desc),
                    first = true,
                    onClick = onOpenSubscription,
                ) { RowChevron() }
            }
        }
        Spacer(Modifier.height(24.dp))

    }
}

@Composable
private fun LocalPanel(available: Boolean, busy: Boolean, onEnable: () -> Unit) {
    Spacer(Modifier.height(8.dp))
    GroupCard {
        Column(Modifier.padding(16.dp)) {
            Text2(stringResource(R.string.account_local_title), strong = true)
            Spacer(Modifier.height(6.dp))
            Text2(stringResource(R.string.account_local_desc))
        }
    }
    Spacer(Modifier.height(16.dp))
    GroupCard {
        Column(Modifier.padding(16.dp)) {
            Text2(stringResource(R.string.account_enable), strong = true)
            Spacer(Modifier.height(6.dp))
            Text2(stringResource(R.string.account_enable_desc))
            Spacer(Modifier.height(14.dp))
            if (!available) {
                Text2(stringResource(R.string.account_unavailable))
            } else {
                MikaButton(
                    text = if (busy) stringResource(R.string.account_working) else stringResource(R.string.account_enable),
                    onClick = onEnable,
                    enabled = !busy,
                )
            }
        }
    }
}

@Composable
private fun SignedInPanel(
    state: AccountState.SignedIn,
    busy: Boolean,
    bindOpen: Boolean,
    onToggleBind: () -> Unit,
    onBind: (String) -> Unit,
    onSignOut: () -> Unit,
) {
    val identity = state.identity
    var email by remember { mutableStateOf("") }

    Spacer(Modifier.height(8.dp))
    GroupCard {
        ListRow(
            icon = null,
            title = stringResource(R.string.account_laaper_no),
            first = true,
            onClick = null,
        ) {
            RowValue(identity.laaperNo.ifBlank { "—" })
        }
        ListRow(icon = null, title = stringResource(R.string.account_status)) {
            if (state.isAnonymous) {
                StatusPill(stringResource(R.string.account_status_anonymous), PillTone.Neutral)
            } else {
                StatusPill(stringResource(R.string.account_status_bound), PillTone.Ok)
            }
        }
        if (state.canSync) {
            ListRow(icon = null, title = stringResource(R.string.account_sync)) {
                StatusPill(stringResource(R.string.account_sync_available), PillTone.Ok)
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    if (state.isAnonymous) {
        GroupCard {
            ListRow(
                icon = null,
                title = stringResource(R.string.account_bind_email),
                subtitle = stringResource(R.string.account_bind_desc),
                first = true,
                onClick = onToggleBind,
            ) { RowChevron() }
            if (bindOpen) {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                    Input2(
                        value = email,
                        onChange = { email = it },
                        placeholder = "you@example.com",
                    )
                    Spacer(Modifier.height(10.dp))
                    MikaButton(
                        text = if (busy) stringResource(R.string.account_working) else stringResource(R.string.account_bind_email),
                        onClick = { if (email.isNotBlank()) onBind(email) },
                        enabled = !busy && email.isNotBlank(),
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    GroupCard {
        ListRow(
            icon = null,
            title = stringResource(R.string.account_sign_out),
            subtitle = stringResource(R.string.account_sign_out_desc),
            first = true,
            onClick = { if (!busy) onSignOut() },
            titleColor = MikaTheme.colors.bad,
        ) { RowChevron() }
    }
}

@Composable
private fun NoticeCard(text: String) {
    GroupCard {
        Column(Modifier.padding(16.dp)) {
            Text2(text)
        }
    }
}

@Composable
private fun Text2(text: String, strong: Boolean = false) {
    androidx.compose.material3.Text(
        text = text,
        style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
        color = if (strong) MikaTheme.colors.ink else MikaTheme.colors.ink2,
    )
}

@Composable
private fun Input2(value: String, onChange: (String) -> Unit, placeholder: String) {
    androidx.compose.material3.OutlinedTextField(
        value = value,
        onValueChange = onChange,
        placeholder = { androidx.compose.material3.Text(placeholder) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
