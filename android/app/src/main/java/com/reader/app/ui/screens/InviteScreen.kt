package com.reader.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.reader.app.sync.PairingCoordinator
import com.reader.app.sync.PhoneInvite
import com.reader.app.ui.theme.ReaderFonts
import com.reader.app.ui.theme.appColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** One pixel for each module, enlarged without blur when it is drawn. */
internal fun qrBitmap(text: String): Bitmap {
  val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 4))
  return Bitmap.createBitmap(IntArray(code.width * code.height) { if (code[it % code.width, it / code.width]) -0x1000000 else -1 },
    code.width, code.height, Bitmap.Config.ARGB_8888)
}

/** Shows a code for another phone and waits for it. */
@Composable
fun InviteScreen(onConnected: () -> Unit, onCancel: () -> Unit) {
  BackHandler(onBack = onCancel)
  val c = appColors()
  val context = LocalContext.current
  val view = LocalView.current
  val invite = remember { PhoneInvite(context.applicationContext) }
  var code by remember { mutableStateOf<PhoneInvite.Code?>(null) }
  var picture by remember { mutableStateOf<Bitmap?>(null) }
  var status by remember { mutableStateOf("Waiting for the other phone…") }
  var round by remember { mutableIntStateOf(0) }
  var over by remember { mutableStateOf(false) }

  // The other phone has to see the code until it has read it.
  DisposableEffect(view) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }

  LaunchedEffect(round) {
    over = false
    status = "Waiting for the other phone…"
    try {
      val shown = invite.create()
      picture = withContext(Dispatchers.Default) { qrBitmap(shown.text) }
      code = shown
      var channelId: String? = null
      while (channelId == null && System.currentTimeMillis() / 1000 < shown.request.expiresAt) {
        channelId = invite.answer(shown)
        if (channelId == null) delay(2_000)
      }
      if (channelId != null) {
        code = null
        status = "The other phone has answered. Confirming…"
        while (System.currentTimeMillis() / 1000 < shown.request.expiresAt + 300) {
          if (invite.confirm(channelId)) {
            PairingCoordinator.scheduleNow(context.applicationContext)
            onConnected()
            return@LaunchedEffect
          }
          delay(2_000)
        }
      }
      status = if (channelId == null) "This code has run out." else "The other phone did not finish. Try again with a new code."
    } catch (error: CancellationException) { throw error }
    catch (_: Exception) { status = "The code could not be made. Try again." }
    code = null
    over = true
  }

  Scaffold(containerColor = c.background) { pad ->
    Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      Text("Connect another phone", fontFamily = ReaderFonts.Ui, fontSize = 20.sp, color = c.text)
      Spacer(Modifier.height(8.dp))
      Text("On the other phone open Reader, then Settings, then Scan a code, and point its camera here.", fontFamily = ReaderFonts.Ui, fontSize = 14.sp, color = c.secondary)
      Spacer(Modifier.height(16.dp))
      val image = picture
      if (code != null && image != null) {
        Box(Modifier.widthIn(max = 420.dp).fillMaxWidth().aspectRatio(1f).background(Color.White).padding(8.dp)) {
          Image(image.asImageBitmap(), "Code for the other phone", Modifier.fillMaxSize(), filterQuality = FilterQuality.None)
        }
        Spacer(Modifier.height(16.dp))
      }
      Text(status, fontFamily = ReaderFonts.Ui, fontSize = 14.sp, color = c.text)
      Spacer(Modifier.height(16.dp))
      Text("Afterwards both phones share new articles, reading positions, lists, labels and highlights, encrypted from phone to phone.",
        fontFamily = ReaderFonts.Ui, fontSize = 13.sp, color = c.secondary)
      Spacer(Modifier.height(12.dp))
      Row {
        TextButton(onClick = onCancel) { Text("Cancel", fontFamily = ReaderFonts.Ui, color = c.text) }
        if (over) Button(onClick = { round++ }) { Text("New code") }
        else code?.let { shown -> TextButton(onClick = {
          context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Reader code", shown.text))
        }) { Text("Copy code") } }
      }
    }
  }
}
