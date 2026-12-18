package vn.nguyenban.nbwebmap.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import vn.nguyenban.nbwebmap.model.Crop
import vn.nguyenban.nbwebmap.service.ScreenBroadcastService
import kotlin.math.roundToInt

@Composable
fun HostScreen(
    vm: HostViewModel,
    onRequestStartBroadcast: () -> Unit,
    onStopBroadcast: () -> Unit
) {
    val context = LocalContext.current
    val isBroadcasting by ScreenBroadcastService.isBroadcasting.collectAsState()
    var showQR by remember { mutableStateOf(false) }
    var showCropAdjustment by remember { mutableStateOf(false) }
    val currentRoom = vm.room

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) vm.loadScreenshot(uri)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        StudioHeader(
            statusText = if (currentRoom != null) "Đang mở" else "Sẵn sàng",
            active = currentRoom != null
        )

        if (currentRoom == null) {
            StudioCard(accent = StudioColors.Gold) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.WorkspacePremium, null, tint = StudioColors.Gold, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("MA GIÁO VIP", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = StudioColors.Gold)
                        }
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(StudioColors.LiveGreen.copy(alpha = 0.12f))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(StudioColors.LiveGreen))
                            Spacer(Modifier.width(5.dp))
                            Text("SẴN SÀNG", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = StudioColors.LiveGreen)
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Shield, null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("MẬT KHẨU", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White.copy(alpha = 0.85f))
                        }
                        OutlinedTextField(
                            value = vm.password,
                            onValueChange = { vm.password = it },
                            placeholder = { Text("Mặc định để trống", fontSize = 14.sp) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = StudioColors.Gold,
                                unfocusedBorderColor = Color.White.copy(alpha = 0.15f),
                                focusedContainerColor = Color.Black.copy(alpha = 0.4f),
                                unfocusedContainerColor = Color.Black.copy(alpha = 0.4f)
                            )
                        )
                    }

                    Button(
                        onClick = { vm.createRoom() },
                        enabled = !vm.working,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = StudioColors.Gold,
                            contentColor = Color.Black
                        )
                    ) {
                        if (vm.working) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Color.Black, strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.Bolt, null, modifier = Modifier.size(22.dp))
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (vm.working) "ĐANG TẠO PHÒNG..." else "TẠO PHÒNG",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Black
                        )
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        TextButton(onClick = { showCropAdjustment = !showCropAdjustment }) {
                            Icon(Icons.Default.Tune, null, tint = Color.White.copy(alpha = 0.55f), modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (showCropAdjustment) "Đóng căn chỉnh bản đồ" else "Căn chỉnh vị trí bản đồ (Tùy chọn)",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White.copy(alpha = 0.55f)
                            )
                        }

                        if (showCropAdjustment) {
                            Spacer(Modifier.height(6.dp))
                            OutlinedButton(
                                onClick = { imagePicker.launch("image/*") },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Tải ảnh chụp màn hình game", fontSize = 13.sp, color = StudioColors.Gold)
                            }
                            vm.previewBitmap?.let { bmp ->
                                Spacer(Modifier.height(8.dp))
                                CropEditorBox(bitmap = bmp, crop = vm.crop, onChange = { vm.updateCrop(it) })
                            }
                            TextButton(onClick = { vm.resetCrop() }) {
                                Text("Đặt lại vị trí chuẩn Liên Quân", fontSize = 12.sp, color = Color(0xFFFFA500))
                            }
                        }
                    }
                }
            }
        } else {
            StudioCard(accent = StudioColors.Aqua) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("MÃ PHÒNG (5 KÝ TỰ)", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = StudioColors.Aqua)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = currentRoom.id,
                                    fontSize = 26.sp,
                                    fontWeight = FontWeight.Black,
                                    fontFamily = FontFamily.Monospace,
                                    color = StudioColors.Gold
                                )
                                Spacer(Modifier.width(8.dp))
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = "Copy ID",
                                    tint = StudioColors.Aqua,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .clickable {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            cm.setPrimaryClip(ClipData.newPlainText("RoomID", currentRoom.id))
                                            vm.message = "Đã sao chép mã phòng: ${currentRoom.id}"
                                        }
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = { showQR = true },
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.QrCode2, null, tint = StudioColors.Aqua, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("QR", color = StudioColors.Aqua, fontWeight = FontWeight.Bold)
                        }
                    }

                    val liveHighlight = vm.isPublisherLive || isBroadcasting
                    val statusTint = if (liveHighlight) StudioColors.LiveGreen else Color(0xFFFFA500)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(statusTint.copy(alpha = 0.12f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(statusTint))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = vm.status,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = statusTint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (vm.viewerNames.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.White.copy(alpha = 0.04f))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Group, null, tint = StudioColors.Aqua, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("${vm.viewersCount}/${vm.maxViewers}:", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                            Spacer(Modifier.width(8.dp))
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                vm.viewerNames.forEach { name ->
                                    Text(
                                        text = name,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = StudioColors.Aqua,
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(StudioColors.Aqua.copy(alpha = 0.15f))
                                            .border(1.dp, StudioColors.Aqua.copy(alpha = 0.4f), CircleShape)
                                            .padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Nút Bật / Tắt phát màn hình MediaProjection
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isBroadcasting) Color(0xFF14733D) else StudioColors.BlueAction)
                            .clickable {
                                if (isBroadcasting) onStopBroadcast() else onRequestStartBroadcast()
                            }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.FiberManualRecord,
                            contentDescription = null,
                            tint = if (isBroadcasting) Color(0xFF4DFF8C) else Color(0xFFFF4759),
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                text = if (isBroadcasting) "ĐANG PHÁT RADAR" else "BẬT PHÁT RADAR",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                text = if (isBroadcasting) "Đang truyền map • Chạm để tắt phát sóng" else "Chạm để cấp quyền quay màn hình",
                                fontSize = 12.sp,
                                color = Color.White.copy(alpha = 0.85f)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, currentRoom.viewerURL)
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "Chia sẻ link xem Map"))
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = StudioColors.Aqua,
                                contentColor = Color.Black
                            )
                        ) {
                            Icon(Icons.Default.Share, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("CHIA SẺ", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        }

                        OutlinedButton(
                            onClick = {
                                onStopBroadcast()
                                vm.closeRoom()
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.StopCircle, null, tint = Color(0xFFFF4759), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("DỪNG PHÁT", color = Color(0xFFFF4759), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        }
                    }
                }
            }
        }

        if (vm.message.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Info, null, tint = Color(0xFFFFA500), modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(vm.message, color = Color(0xFFFFA500), fontSize = 14.sp)
            }
        }

        HeroBanner()
    }

    if (showQR && currentRoom != null) {
        val qrBitmap = remember(currentRoom.viewerURL) { generateQrBitmap(currentRoom.viewerURL) }
        AlertDialog(
            onDismissRequest = { showQR = false },
            title = { Text("Quét để xem bản đồ", fontWeight = FontWeight.Bold) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    qrBitmap?.let {
                        Image(
                            bitmap = it.asImageBitmap(),
                            contentDescription = "QR Code",
                            modifier = Modifier
                                .size(240.dp)
                                .background(Color.White)
                                .padding(12.dp)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("Link có chứa quyền xem. Chỉ gửi cho người bạn muốn chia sẻ.", fontSize = 13.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { showQR = false }) { Text("Đóng") }
            }
        )
    }
}

@Composable
private fun CropEditorBox(bitmap: Bitmap, crop: Crop, onChange: (Crop) -> Unit) {
    val aspect = if (bitmap.height > 0) bitmap.width.toFloat() / bitmap.height.toFloat() else 2.165f
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(aspect)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, StudioColors.Aqua.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
    ) {
        val density = LocalDensity.current
        val wPx = with(density) { maxWidth.toPx() }
        val hPx = with(density) { maxHeight.toPx() }

        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.FillBounds,
            modifier = Modifier.fillMaxSize()
        )
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(crop) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        val nx = (crop.x + drag.x / wPx).coerceIn(0.0, 1.0 - crop.width)
                        val ny = (crop.y + drag.y / hPx).coerceIn(0.0, 1.0 - crop.height)
                        onChange(crop.copy(x = nx, y = ny))
                    }
                }
        ) {
            val left = (crop.x * size.width).toFloat()
            val top = (crop.y * size.height).toFloat()
            val rw = (crop.width * size.width).toFloat()
            val rh = (crop.height * size.height).toFloat()
            drawRect(
                color = Color(0xFF00FFB3).copy(alpha = 0.2f),
                topLeft = Offset(left, top),
                size = Size(rw, rh)
            )
            drawRect(
                color = Color(0xFF00FFB3),
                topLeft = Offset(left, top),
                size = Size(rw, rh),
                style = Stroke(width = 4f)
            )
        }
        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        ((crop.x + crop.width) * wPx).roundToInt() - 24,
                        ((crop.y + crop.height) * hPx).roundToInt() - 24
                    )
                }
                .size(22.dp)
                .clip(CircleShape)
                .background(Color(0xFF00FFB3))
                .pointerInput(crop) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        val nw = (crop.width + drag.x / wPx).coerceIn(0.04, 1.0 - crop.x)
                        val nh = (crop.height + drag.y / hPx).coerceIn(0.04, 1.0 - crop.y)
                        onChange(crop.copy(width = nw, height = nh))
                    }
                }
        )
    }
}

private fun generateQrBitmap(content: String): Bitmap? = runCatching {
    val size = 512
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
    for (x in 0 until size) {
        for (y in 0 until size) {
            bmp.setPixel(x, y, if (matrix[x, y]) AndroidColor.BLACK else AndroidColor.WHITE)
        }
    }
    bmp
}.getOrNull()
