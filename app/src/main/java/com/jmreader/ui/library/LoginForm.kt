package com.jmreader.ui.library

import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.JmRepository
import com.jmreader.data.model.JmException
import com.jmreader.data.model.userMessage
import com.jmreader.ui.components.IosSwitch
import com.jmreader.ui.components.IosTextField
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosHairline
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.IosLabelSecondary

import kotlinx.coroutines.launch
@Composable
internal fun LoginForm(repo: JmRepository, compact: Boolean = false) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var remember by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val toast = com.jmreader.ui.common.rememberToaster()
    fun submit() {
        if (loading) return
        if (username.isBlank() || password.isBlank()) {
            error = "請輸入帳號與密碼"
            return
        }
        loading = true
        error = null
        scope.launch {
            val save = remember
            runCatchingCancellable { repo.login(username.trim(), password, save) }
                .onSuccess { if (save && !repo.auth.hasCredentials) toast("登入成功，但無法記住密碼", long = true) }
                .onFailure { error = if (it is JmException.Auth) "帳號或密碼錯誤" else it.userMessage() }
            loading = false
        }
    }

    Column(
        modifier = if (compact) {
            // 弹窗内：不占满整屏，随键盘滚动，避免输入框被顶出屏幕
            Modifier
                .fillMaxWidth()
                .imePadding().verticalScroll(rememberScrollState())
        } else {
            Modifier.fillMaxSize().padding(20.dp)
        },
        verticalArrangement = if (compact) Arrangement.Top else Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val shape = RoundedCornerShape(12.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (compact) {
                        Modifier
                    } else {
                        Modifier
                            .clip(shape)
                            .background(IosCardWhite)
                            .border(0.5.dp, IosHairline, shape)
                    },
                )
                .padding(if (compact) 0.dp else 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!compact) {
                Text(
                    text = "登入 JM 帳號",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = IosLabelPrimary,
                )
            }
            Text(
                text = "同步你的雲端書架、收藏夾與閱讀記錄",
                fontSize = 12.sp,
                color = IosLabelSecondary,
                modifier = Modifier.padding(top = if (compact) 0.dp else 4.dp),
            )
            IosTextField(
                value = username,
                onValueChange = { username = it },
                placeholder = "帳號",
                modifier = Modifier.fillMaxWidth().padding(top = if (compact) 12.dp else 18.dp),
            )
            IosTextField(
                value = password,
                onValueChange = { password = it },
                placeholder = "密碼",
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("記住密碼（自動登入）", fontSize = 14.sp, color = IosLabelPrimary)
                IosSwitch(checked = remember, onCheckedChange = { remember = it })
            }
            if (error != null) {
                Text(
                    text = error!!,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
            Button(
                onClick = { submit() },
                enabled = !loading,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
            ) {
                if (loading) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Text(
                        "登入",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(vertical = 3.dp),
                    )
                }
            }
            Text(
                text = "密碼以 Android Keystore 加密保存，僅用於自動登入",
                fontSize = 11.sp,
                color = IosLabelSecondary,
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}
