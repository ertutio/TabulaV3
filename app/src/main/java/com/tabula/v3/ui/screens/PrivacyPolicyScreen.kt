package com.tabula.v3.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tabula.v3.ui.theme.LocalIsDarkTheme
import com.tabula.v3.ui.util.HapticFeedback

internal const val CLEANUP_PRIVACY_SUMMARY =
    "整理和文字识别在手机上完成。文字复核默认关闭。授权后，符合条件的脱敏文字会发给所选服务，不发送图片。"

/**
 * 隐私政策页面
 */
@Composable
fun PrivacyPolicyScreen(
    onNavigateBack: () -> Unit
) {
    val context = LocalContext.current
    val isDarkTheme = LocalIsDarkTheme.current
    
    val backgroundColor = if (isDarkTheme) Color.Black else Color(0xFFF2F2F7)
    val textColor = if (isDarkTheme) Color.White else Color.Black
    val secondaryTextColor = if (isDarkTheme) Color.White.copy(alpha = 0.7f) else Color.Black.copy(alpha = 0.6f)
    
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
            .statusBarsPadding()
    ) {
        // 顶部导航栏
        IconButton(
            onClick = {
                HapticFeedback.lightTap(context)
                onNavigateBack()
            },
            modifier = Modifier.padding(start = 8.dp, top = 8.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = "返回",
                tint = textColor
            )
        }
        
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
        ) {
            // 标题
            Text(
                text = "隐私政策",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = textColor,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            
            Text(
                text = "更新于 2026 年 12 月",
                style = MaterialTheme.typography.bodySmall,
                color = secondaryTextColor,
                modifier = Modifier.padding(bottom = 24.dp)
            )

            SectionContent(CLEANUP_PRIVACY_SUMMARY, textColor)

            SectionTitle("相册访问与本地记录", textColor)
            SectionContent(
                "Tabula 读取你允许访问的照片，用于浏览、整理、归档和清理。你可以在系统设置中更改相册权限。\n\n" +
                    "应用在手机上保存偏好、图集、回收站记录和整理进度。为避免重复识别，还会缓存识别出的原文和判断结果。" +
                    "这些记录可能包含私人信息，请保护好设备。在系统中清除应用数据会一并清除本地进度和回收站记录。",
                secondaryTextColor
            )

            SectionTitle("可选的文字复核", textColor)
            SectionContent(
                "你可以选择 DeepSeek 或 OpenCode Go。Tabula 用你配置的 API Key 向对应服务验证身份。" +
                    "只有本地仍待判断且通过保护与脱敏检查的内容才会送审。复核请求不含原图、缩略图或文件路径。\n\n" +
                    "摘要复核发送脱敏文字摘要。长期授权只适用于你选定的服务，之后的批次可自动复核。" +
                    "详细复核会发送符合条件的完整脱敏文字，每批都要单独同意。主动重试只发送已登记未完成项的脱敏摘要。\n\n" +
                    "自动脱敏可能遗漏隐私信息。请先了解所选服务的数据处理和收费规则，敏感照片请使用「仅本地」。",
                secondaryTextColor
            )

            SectionTitle("管理授权", textColor)
            SectionContent(
                "在整理选项的「文字复核」中可切回「仅本地」。要停止以后批次的自动复核，请在「服务设置」中关闭对应服务的长期授权。" +
                    "你也可以在「管理服务」中删除本机保存的 Key。关闭授权不能撤回已发送的内容。",
                secondaryTextColor
            )

            SectionTitle("下载、更新与分享", textColor)
            SectionContent(
                "首次启用快速初筛时，应用会在你确认后联网下载模型和运行组件，初筛在手机上完成。" +
                    "检查更新会访问 GitHub，确认下载后由系统获取安装包。联网时，服务方可以看到连接所需的 IP 地址等信息。\n\n" +
                    "主动分享或通过 Tabula 中转分享时，接收应用可以读取你选择的图片。请确认接收方。",
                secondaryTextColor
            )

            SectionTitle("未成年人和隐私保护", textColor)
            SectionContent(
                "Tabula 不面向 13 岁以下儿童。请勿将未成年人的敏感信息发送给外部服务。应用未接入广告或行为追踪服务。",
                secondaryTextColor
            )

            SectionTitle("政策变更与反馈", textColor)
            SectionContent(
                "重要变更会随版本更新说明发布。如有疑问，可通过 GitHub 项目反馈，请勿在公开反馈中附上密钥或私人照片。",
                secondaryTextColor
            )

            Spacer(modifier = Modifier.height(40.dp).navigationBarsPadding())
        }
    }
}

@Composable
private fun SectionTitle(title: String, textColor: Color) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = textColor,
        modifier = Modifier.padding(top = 20.dp, bottom = 8.dp)
    )
}

@Composable
private fun SectionContent(content: String, textColor: Color) {
    Text(
        text = content,
        style = MaterialTheme.typography.bodyMedium,
        color = textColor,
        lineHeight = 24.sp
    )
}
