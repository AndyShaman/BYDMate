package com.bydmate.app.ui.settings

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bydmate.app.R
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.components.QrCode
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ScaledDialogContent

/** Primary worldwide & CIS card/Apple Pay/PayPal/SBP donation page via Lava.top. */
const val DONATION_LAVA_URL = "https://app.lava.top/ai-handler"

/** One 0x address that receives USDT on every supported EVM chain. Kept in code rather
 *  than a string resource because it is identical in every locale and must never be
 *  accidentally translated, re-formatted, or line-wrapped by a localization pass. */
const val DONATION_ADDRESS = "0xBca867Ae608428ac869D4B44C875446C6137b803"

/** ЮMoney fundraise page: card / SberPay / ЮMoney wallet payment. Kept in code for the
 *  same reasons as [DONATION_ADDRESS] -- identical in every locale, must not be translated. */
const val DONATION_YOOMONEY_URL = "https://yoomoney.ru/fundraise/1K60HLUIS32.260908"

/** Supported donation channels in display priority order. */
enum class DonateMethod { LAVA_TOP, USDT_EVM, YOOMONEY }

/** Canonical display order placing Lava.top first above USDT EVM and YooMoney. */
val DONATION_METHODS_ORDER: List<DonateMethod> = listOf(
    DonateMethod.LAVA_TOP,
    DonateMethod.USDT_EVM,
    DonateMethod.YOOMONEY,
)

/** AUTO = the once-per-version prompt on app entry (two dismiss options); SETTINGS = the
 *  same content opened deliberately from the settings rail/card (single "Close" button). */
enum class DonateEntry { AUTO, SETTINGS }

/** Prefs mirror of [com.bydmate.app.service.UpdateChecker]'s companion helpers: a "seen
 *  version" so the auto prompt appears at most once per app version, plus a permanent
 *  opt-out set when the user taps "I already supported". */
object DonationReminder {
    private const val PREFS = "donation_prefs"
    private const val KEY_SEEN_VERSION = "donation_seen_version"
    private const val KEY_OPTOUT = "donation_optout"

    /** True when the auto prompt should show for [currentVersion]: the user has not opted
     *  out and has not already seen it on this version. */
    fun shouldShow(context: Context, currentVersion: String): Boolean {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getBoolean(KEY_OPTOUT, false)) return false
        return p.getString(KEY_SEEN_VERSION, null) != currentVersion
    }

    fun markSeen(context: Context, currentVersion: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SEEN_VERSION, currentVersion).apply()
    }

    fun setOptedOut(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_OPTOUT, true).apply()
    }
}

/**
 * Full-screen donation prompt sized for the DiLink car display: Lava.top primary card
 * first (worldwide + CIS cards, Apple Pay, PayPal, SBP), followed by USDT EVM and YooMoney
 * in a two-column row below.
 */
@Composable
fun DonateDialog(
    entry: DonateEntry,
    onDismiss: () -> Unit,
    onAlreadySupported: () -> Unit = {},
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val copiedAddressToast = stringResource(R.string.donate_copied_toast)
    val copiedLinkToast = stringResource(R.string.donate_link_copied_toast)

    fun copyAndToast(value: String, toast: String) {
        clipboard.setText(AnnotatedString(value))
        Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        ScaledDialogContent {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) { onDismiss() },
                contentAlignment = Alignment.Center,
            ) {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
                    modifier = Modifier
                        .fillMaxWidth(0.72f)
                        .fillMaxHeight(0.92f)
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() },
                        ) {},
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        BydModalHeader(
                            title = stringResource(
                                if (entry == DonateEntry.AUTO) R.string.donate_auto_title
                                else R.string.donate_settings_title,
                            ),
                            onClose = onDismiss,
                        )
                        Spacer(Modifier.height(10.dp))
                        Column(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    if (entry == DonateEntry.AUTO) R.string.donate_auto_body
                                    else R.string.donate_settings_body,
                                ),
                                color = colors.textSecondary,
                                fontSize = 15.sp,
                                lineHeight = 22.sp,
                            )
                            Text(
                                text = stringResource(R.string.donate_qr_hint),
                                color = colors.accentGreen,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            LavaDonateCard(
                                onCopyLink = { copyAndToast(DONATION_LAVA_URL, copiedLinkToast) },
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(20.dp),
                            ) {
                                UsdtDonateColumn(
                                    onCopyAddress = { copyAndToast(DONATION_ADDRESS, copiedAddressToast) },
                                    modifier = Modifier.weight(1f),
                                )
                                YooMoneyDonateColumn(
                                    onCopyLink = { copyAndToast(DONATION_YOOMONEY_URL, copiedLinkToast) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        DonateDialogActions(
                            entry = entry,
                            onDismiss = onDismiss,
                            onAlreadySupported = onAlreadySupported,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LavaDonateCard(onCopyLink: () -> Unit) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.cardSurface,
        border = BorderStroke(1.dp, colors.accentGreenBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(180.dp)
                    .background(Color.White, RoundedCornerShape(12.dp))
                    .border(1.dp, colors.cardBorder, RoundedCornerShape(12.dp))
                    .padding(8.dp),
            ) {
                QrCode(
                    text = DONATION_LAVA_URL,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.donate_lava_label),
                    color = colors.accentGreen,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.donate_lava_body),
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )
                DonateCodeBox(text = DONATION_LAVA_URL)
                DonateCopyButton(
                    label = stringResource(R.string.donate_copy_link_button),
                    onClick = onCopyLink,
                )
            }
        }
    }
}

@Composable
private fun UsdtDonateColumn(
    onCopyAddress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(R.string.donate_address_label),
            color = colors.textMuted,
            fontSize = 12.sp,
            modifier = Modifier.fillMaxWidth(),
        )
        Box(
            modifier = Modifier
                .size(180.dp)
                .background(Color.White, RoundedCornerShape(14.dp))
                .border(1.dp, colors.cardBorder, RoundedCornerShape(14.dp))
                .padding(10.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.donate_qr),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
            )
        }
        DonateCodeBox(text = DONATION_ADDRESS)
        DonateCopyButton(
            label = stringResource(R.string.donate_copy_button),
            onClick = onCopyAddress,
        )
        Text(
            text = stringResource(R.string.donate_networks),
            color = colors.textSecondary,
            fontSize = 13.sp,
            lineHeight = 19.sp,
        )
        Text(
            text = stringResource(R.string.donate_warning),
            color = colors.accentOrange,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.accentOrange.copy(alpha = 0.09f), RoundedCornerShape(12.dp))
                .border(1.dp, colors.accentOrange.copy(alpha = 0.28f), RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun YooMoneyDonateColumn(
    onCopyLink: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(R.string.donate_card_label),
            color = colors.textMuted,
            fontSize = 12.sp,
            modifier = Modifier.fillMaxWidth(),
        )
        Box(
            modifier = Modifier
                .size(180.dp)
                .background(Color.White, RoundedCornerShape(14.dp))
                .border(1.dp, colors.cardBorder, RoundedCornerShape(14.dp))
                .padding(10.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.donate_qr_yoomoney),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
            )
        }
        DonateCodeBox(text = DONATION_YOOMONEY_URL)
        DonateCopyButton(
            label = stringResource(R.string.donate_copy_link_button),
            onClick = onCopyLink,
        )
        Text(
            text = stringResource(R.string.donate_card_body),
            color = colors.textSecondary,
            fontSize = 13.sp,
            lineHeight = 19.sp,
        )
    }
}

@Composable
private fun DonateCodeBox(text: String) {
    val colors = BydTheme.colors
    Text(
        text = text,
        color = colors.textPrimary,
        fontFamily = FontFamily.Monospace,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.cardSurface, RoundedCornerShape(12.dp))
            .border(1.dp, colors.cardBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

@Composable
private fun DonateCopyButton(label: String, onClick: () -> Unit) {
    val colors = BydTheme.colors
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, colors.accentGreen),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.accentGreen),
        modifier = Modifier.heightIn(min = 48.dp),
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun DonateDialogActions(
    entry: DonateEntry,
    onDismiss: () -> Unit,
    onAlreadySupported: () -> Unit,
) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
    ) {
        if (entry == DonateEntry.AUTO) {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = stringResource(R.string.donate_later_button),
                    color = colors.textSecondary,
                    fontSize = 16.sp,
                )
            }
            Button(
                onClick = onAlreadySupported,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accentGreen,
                    contentColor = colors.onAccent,
                ),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = stringResource(R.string.donate_already_button),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        } else {
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accentGreen,
                    contentColor = colors.onAccent,
                ),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = stringResource(R.string.donate_close_button),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}
