package com.uacspoofer.mobile.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.NewReleases
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material.icons.outlined.SupportAgent
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.uacspoofer.mobile.BuildConfig
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import com.uacspoofer.mobile.platform.CAN_SHOW_DOWNLOADED_UPDATE
import com.uacspoofer.mobile.platform.platformText
import com.uacspoofer.mobile.platform.showDownloadedUpdate
import com.uacspoofer.mobile.ui.theme.UacColors
import com.uacspoofer.mobile.update.AppRelease
import com.uacspoofer.mobile.update.AppUpdateManager
import com.uacspoofer.mobile.update.UpdateUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private val SupportPurple = Color(0xFF9A72FF)
private val TelegramBlue = Color(0xFF37AEE2)

@Composable
internal fun SupportScreen(
    onMenuClick: () -> Unit,
    updateState: UpdateUiState,
    onCheckForUpdate: () -> Unit,
    onUpdate: (AppRelease) -> Unit,
) {
    val context = LocalContext.current
    val direction = if (LocalHomePersian.current) LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        ToolPageScaffold(
            accent = SupportPurple,
            textStyle = homeLocalizedTextStyle().copy(textAlign = TextAlign.Start),
            header = {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                ToolPageHeader(
                    title = homeText("Support", "پشتیبانی"),
                    subtitle = homeText("App version and credits", "نسخهٔ برنامه و سازندگان"),
                    icon = Icons.Outlined.SupportAgent,
                    accent = SupportPurple,
                    onMenuClick = onMenuClick,
                )
                }
            },
        ) {
                item { SupportSectionLabel(homeText("Application", "برنامه")) }
                item {
                    VersionAndUpdateCard(
                        state = updateState,
                        onCheckForUpdate = onCheckForUpdate,
                        onUpdate = onUpdate,
                    )
                }
                item { SupportCredit() }
                item { Spacer(Modifier.height(8.dp).navigationBarsPadding()) }
        }
    }
}

/** Credit block. The original-project line is kept, as the project's license terms require. */
@Composable
private fun SupportCredit() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "Created By Floxu1\nAnd Run By ER",
            color = SupportPurple,
            fontSize = 26.sp,
            lineHeight = 34.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "Modified version of UAC SNI Spoofer Android\ngithub.com/Floxu1/UAC-SNI-Spoofer-Android \u00B7 AGPL-3.0",
            color = UacColors.TextSecondary,
            fontSize = 10.sp,
            lineHeight = 15.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun SupportSectionLabel(text: String) {
    val persian = LocalHomePersian.current
    Text(
        text = if (persian) text else text.uppercase(),
        color = UacColors.TextSecondary,
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = if (persian) 0.sp else 1.2.sp,
        textAlign = TextAlign.Start,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 3.dp),
    )
}

@Composable
private fun UpdateErrorToLog(state: UpdateUiState) {
    if (state !is UpdateUiState.Error) return
    LaunchedEffect(state) {
        if (loggedUpdateError !== state) {
            loggedUpdateError = state
            AppLogRepository.warning(LogSource.APP, "Update failed: ${state.message}")
        }
    }
}

private var loggedUpdateError: UpdateUiState.Error? = null

@Composable
private fun SupportIntroCard() {
    val shape = RoundedCornerShape(23.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.horizontalGradient(listOf(Color(0xFF241D50), Color(0xFF121C35))),
                shape,
            )
            .border(1.dp, SupportPurple.copy(alpha = 0.34f), shape)
            .padding(17.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .background(SupportPurple.copy(alpha = 0.14f), CircleShape)
                .border(1.dp, SupportPurple.copy(alpha = 0.28f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.SupportAgent, null, tint = SupportPurple, modifier = Modifier.size(24.dp))
        }
        Spacer(Modifier.size(13.dp))
        Column(Modifier.weight(1f)) {
            Text(homeText("We're here to help", "اینجاییم تا کمکت کنیم"), color = UacColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(3.dp))
            Text(
                homeText(
                    "Follow releases, ask questions and join the UAC community.",
                    "خبر نسخه‌های جدید رو دنبال کن، سؤال‌هات رو بپرس و با جامعه ${supportLtr("UAC")} در ارتباط باش.",
                ),
                color = UacColors.TextSecondary,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
            )
        }
    }
}

@Composable
private fun SupportLinkCard(
    title: String,
    address: String,
    icon: ImageVector,
    accent: Color,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(ToolCardBrush, shape)
            .border(1.dp, accent.copy(alpha = 0.22f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(39.dp).background(accent.copy(alpha = 0.13f), RoundedCornerShape(13.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = accent, modifier = Modifier.size(21.dp))
        }
        Spacer(Modifier.size(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = UacColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(address, color = UacColors.TextSecondary, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
            Icon(
                Icons.Outlined.OpenInNew,
                homeText("Open $title", "باز کردن $title"),
                tint = accent.copy(alpha = 0.82f),
                modifier = Modifier.size(18.dp),
            )
    }
}

@Composable
private fun VersionAndUpdateCard(
    state: UpdateUiState,
    onCheckForUpdate: () -> Unit,
    onUpdate: (AppRelease) -> Unit,
) {
    val availableRelease = when (state) {
        is UpdateUiState.Available -> state.release
        is UpdateUiState.Error -> state.release
        else -> null
    }
    val status = when (state) {
        UpdateUiState.Idle -> homeText(
            "Automatic GitHub release checks are enabled",
            "بررسی خودکار نسخه‌های جدید در ${supportLtr("GitHub")} فعاله",
        )
        UpdateUiState.Checking -> homeText(
            "Checking GitHub Releases…",
            "در حال بررسی ${supportLtr("GitHub Releases")}…",
        )
        UpdateUiState.UpToDate -> homeText("You are using the latest release", "از آخرین نسخه استفاده می‌کنی")
        is UpdateUiState.Available -> homeText(
            "Version ${state.release.version} is ready",
            "نسخه ${supportLtr(state.release.version)} آماده‌ست",
        )
        is UpdateUiState.Downloading -> state.progress?.let {
            homeText("Downloading update… $it%", "در حال دانلود به‌روزرسانی… ${supportLtr("$it%")}")
        } ?: homeText("Downloading update…", "در حال دانلود به‌روزرسانی…")
        is UpdateUiState.Ready -> homeText(
            "Downloaded. Open your Downloads folder and install the file.",
            "دانلود شد. به پوشهٔ دانلودها برو و فایل رو نصب کن.",
        )
        is UpdateUiState.Error -> updateErrorText(state.message, LocalHomePersian.current)
    }
    UpdateErrorToLog(state)
    val readyFile = (state as? UpdateUiState.Ready)?.fileName?.takeIf { CAN_SHOW_DOWNLOADED_UPDATE }
    val scope = rememberCoroutineScope()
    val statusColor by animateColorAsState(
        targetValue = when (state) {
            UpdateUiState.UpToDate -> UacColors.ConnectedGreen
            is UpdateUiState.Available -> SupportPurple
            is UpdateUiState.Error -> UacColors.ErrorRed
            else -> UacColors.TextSecondary
        },
        animationSpec = UacMotion.standard(),
        label = "updateStatusColor",
    )
    val shape = RoundedCornerShape(21.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ToolCardBrush, shape)
            .border(1.dp, Color.White.copy(alpha = 0.08f), shape)
            .animateContentSize(UacMotion.size)
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier.size(43.dp).background(SupportPurple.copy(alpha = 0.13f), RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.NewReleases, null, tint = SupportPurple, modifier = Modifier.size(23.dp))
            }
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(homeText("Current version", "نسخه فعلی"), color = UacColors.TextSecondary, fontSize = 10.5.sp)
                Text(
                    homeLatinDigits(homeLtr("v${BuildConfig.VERSION_NAME}")),
                    color = UacColors.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (state == UpdateUiState.Checking) {
                CircularProgressIndicator(modifier = Modifier.size(21.dp), color = SupportPurple, strokeWidth = 2.dp)
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            status,
            modifier = Modifier.fillMaxWidth(),
            color = statusColor,
            fontSize = 11.5.sp,
            textAlign = if (LocalHomePersian.current) TextAlign.Right else TextAlign.Start,
            style = LocalTextStyle.current.copy(
                textDirection = if (LocalHomePersian.current) TextDirection.Rtl else TextDirection.Content,
            ),
        )
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = {
                when {
                    readyFile != null -> scope.launch(Dispatchers.IO) { showDownloadedUpdate(readyFile) }
                    availableRelease != null -> onUpdate(availableRelease)
                    else -> onCheckForUpdate()
                }
            },
            enabled = state !is UpdateUiState.Downloading && state != UpdateUiState.Checking,
            modifier = Modifier.fillMaxWidth().height(43.dp),
            shape = RoundedCornerShape(13.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6B49C7), contentColor = Color.White),
        ) {
            Icon(
                when {
                    readyFile != null -> Icons.Outlined.FolderOpen
                    availableRelease != null -> Icons.Outlined.Download
                    else -> Icons.Outlined.NewReleases
                },
                null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(7.dp))
            Text(
                when {
                    readyFile != null -> homeText("Open folder", "باز کردن پوشه")
                    availableRelease != null -> homeText("Update now", "همین حالا به‌روزرسانی کن")
                    else -> homeText("Check for updates", "بررسی نسخه جدید")
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
internal fun AppUpdateDialog(
    state: UpdateUiState,
    onUpdate: (AppRelease) -> Unit,
    onDismiss: () -> Unit,
) {
    val release = when (state) {
        is UpdateUiState.Available -> state.release
        is UpdateUiState.Downloading -> state.release
        is UpdateUiState.Ready -> state.release
        is UpdateUiState.Error -> state.release
        else -> null
    } ?: return
    val downloading = state is UpdateUiState.Downloading
    val title = when (state) {
        is UpdateUiState.Downloading -> homeText("Downloading update", "در حال دانلود به‌روزرسانی")
        is UpdateUiState.Ready -> homeText("Download complete", "دانلود کامل شد")
        is UpdateUiState.Error -> homeText("Update interrupted", "به‌روزرسانی متوقف شد")
        else -> homeText("A new update is ready", "نسخه جدید آماده‌ست")
    }
    val description = when (state) {
        is UpdateUiState.Downloading -> homeText(
            "The APK will be saved in Downloads.",
            "فایل نصب در پوشهٔ دانلودها ذخیره می‌شود.",
        )
        is UpdateUiState.Ready -> homeText(
            "To finish the update, open the Downloads folder on your phone and install this file:",
            "برای نصب نسخهٔ جدید، به پوشهٔ دانلودهای گوشی (${supportLtr("Downloads")}) برو و این فایل رو نصب کن:",
        )
        is UpdateUiState.Error -> updateErrorText(state.message, LocalHomePersian.current)
        else -> homeText(
            "Version ${release.version} is available. Download it securely from the official GitHub release.",
            "نسخه ${supportLtr(release.version)} آماده‌ست. فایل از ${supportLtr("Release")} رسمی ${supportLtr("GitHub")} به‌صورت امن دانلود می‌شه.",
        )
    }

    UpdateErrorToLog(state)
    val readyFile = (state as? UpdateUiState.Ready)?.fileName?.takeIf { CAN_SHOW_DOWNLOADED_UPDATE }
    val scope = rememberCoroutineScope()
    val shownProgress by animateFloatAsState(
        targetValue = ((state as? UpdateUiState.Downloading)?.progress ?: 0).coerceIn(0, 100) / 100f,
        animationSpec = UacMotion.standard(),
        label = "updateProgress",
    )
    val appeared = remember { MutableTransitionState(false).apply { targetState = true } }
    val direction = if (LocalHomePersian.current) LayoutDirection.Rtl else LayoutDirection.Ltr
    val localizedTextStyle = homeLocalizedTextStyle().copy(textAlign = TextAlign.Start)
    CompositionLocalProvider(LocalTextStyle provides localizedTextStyle) {
    Dialog(
        onDismissRequest = { if (!downloading) onDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = !downloading,
            dismissOnClickOutside = !downloading,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.70f)).padding(22.dp),
            contentAlignment = Alignment.Center,
        ) {
            CompositionLocalProvider(LocalLayoutDirection provides direction, LocalTextStyle provides localizedTextStyle) {
            AnimatedVisibility(
                visibleState = appeared,
                enter = fadeIn(tween(UacMotion.PAGE_MS, easing = UacMotion.Enter)) +
                    scaleIn(tween(UacMotion.PAGE_MS, easing = UacMotion.Enter), initialScale = 0.94f),
            ) {
            Surface(
                modifier = Modifier.fillMaxWidth().widthIn(max = 410.dp),
                shape = RoundedCornerShape(28.dp),
                color = Color(0xFF0B1625),
                border = BorderStroke(1.dp, SupportPurple.copy(alpha = 0.38f)),
                shadowElevation = 22.dp,
            ) {
                Column(
                    Modifier.animateContentSize(UacMotion.size).padding(21.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .background(
                                Brush.radialGradient(listOf(SupportPurple.copy(alpha = 0.34f), SupportPurple.copy(alpha = 0.10f))),
                                CircleShape,
                            )
                            .border(1.dp, SupportPurple.copy(alpha = 0.38f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (downloading) Icons.Outlined.Download else Icons.Outlined.NewReleases,
                            null,
                            tint = Color(0xFFC7B4FF),
                            modifier = Modifier.size(29.dp),
                        )
                    }
                    Spacer(Modifier.height(15.dp))
                    Text(title, color = UacColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        description,
                        color = UacColors.TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    Spacer(Modifier.height(14.dp))
                    Surface(color = SupportPurple.copy(alpha = 0.10f), shape = RoundedCornerShape(12.dp)) {
                        Text(
                            homeLatinDigits(
                                if (state is UpdateUiState.Ready) supportLtr(state.fileName)
                                else homeLtr("v${BuildConfig.VERSION_NAME}  →  v${release.version}"),
                            ),
                            color = Color(0xFFD7CAFF),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                        )
                    }
                    if (state is UpdateUiState.Downloading) {
                        Spacer(Modifier.height(17.dp))
                        if (state.progress == null) {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(4.dp),
                                color = SupportPurple,
                                trackColor = Color.White.copy(alpha = 0.08f),
                            )
                        } else {
                            LinearProgressIndicator(
                                progress = { shownProgress },
                                modifier = Modifier.fillMaxWidth().height(4.dp),
                                color = SupportPurple,
                                trackColor = Color.White.copy(alpha = 0.08f),
                            )
                        }
                        Spacer(Modifier.height(7.dp))
                        Text(homeLtr("${state.progress ?: 0}%"), color = Color(0xFFD7CAFF), fontSize = 10.5.sp)
                    } else {
                        Spacer(Modifier.height(18.dp))
                        Button(
                            onClick = {
                                when {
                                    readyFile != null -> scope.launch(Dispatchers.IO) { showDownloadedUpdate(readyFile) }
                                    state is UpdateUiState.Ready -> onDismiss()
                                    else -> onUpdate(release)
                                }
                            },
                            modifier = Modifier.fillMaxWidth().height(47.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7652D5), contentColor = Color.White),
                        ) {
                            if (readyFile != null) {
                                Icon(Icons.Outlined.FolderOpen, null, modifier = Modifier.size(19.dp))
                                Spacer(Modifier.size(8.dp))
                            } else if (state !is UpdateUiState.Ready) {
                                Icon(Icons.Outlined.Download, null, modifier = Modifier.size(19.dp))
                                Spacer(Modifier.size(8.dp))
                            }
                            Text(
                                when {
                                    readyFile != null -> homeText("Open folder", "باز کردن پوشه")
                                    state is UpdateUiState.Ready -> homeText("Got it", "متوجه شدم")
                                    state is UpdateUiState.Error -> homeText("Try again", "دوباره امتحان کن")
                                    else -> homeText("Download", "دانلود")
                                },
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        if (state !is UpdateUiState.Ready) {
                            TextButton(onClick = onDismiss) {
                                Text(homeText("Later", "بعداً"), color = UacColors.TextSecondary)
                            }
                        } else if (readyFile != null) {
                            TextButton(onClick = onDismiss) {
                                Text(homeText("Got it", "متوجه شدم"), color = UacColors.TextSecondary)
                            }
                        }
                    }
                }
            }
            }
            }
        }
    }
    }
}

internal fun supportLtr(value: String): String = "\u2066$value\u2069"

internal fun openExternalLink(context: Context, url: String) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private const val TELEGRAM_CHANNEL_URL = "https://t.me/UacSniSpoofer"
private const val TELEGRAM_GROUP_URL = "https://t.me/UacSniSpooferGroup"
