package vn.nguyenban.nbwebmap.ui

import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import vn.nguyenban.nbwebmap.rtc.LivePeer

@Composable
fun ViewerScreen(
    vm: ViewerViewModel,
    inPictureInPicture: Boolean,
    onEnterPiP: () -> Unit
) {
    val context = LocalContext.current
    var nameInput by remember { mutableStateOf(vm.viewerName) }
    var roomOrLink by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var renameInput by remember { mutableStateOf(vm.viewerName) }

    LaunchedEffect(Unit) {
        if (roomOrLink.isEmpty()) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim() ?: ""
            if (clip.contains("https://") || (clip.length in 4..16 && !clip.contains(" "))) {
                roomOrLink = clip
            }
        }
    }

    LaunchedEffect(vm.viewerName) {
        renameInput = vm.viewerName
    }

    if (inPictureInPicture) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            WebRTCVideoView(
                track = vm.currentVideoTrack,
                onFirstFrame = { vm.markFirstFrameRendered() },
                modifier = Modifier
                    .fillMaxSize()
                    .aspectRatio(1f)
            )
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        StudioHeader(
            statusText = if (vm.connected) "Đang xem" else "Sẵn sàng",
            active = vm.connected
        )

        if (!vm.connected) {
            StudioCard(accent = StudioColors.Gold) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "VÀO PHÒNG XEM MAP",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp,
                        color = Color.White
                    )

                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        leadingIcon = { Icon(Icons.Default.Person, null, tint = StudioColors.Gold, modifier = Modifier.size(18.dp)) },
                        placeholder = { Text("Tên của bạn...", fontSize = 14.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = StudioColors.Gold,
                            unfocusedBorderColor = Color.White.copy(alpha = 0.15f),
                            focusedContainerColor = Color.Black.copy(alpha = 0.45f),
                            unfocusedContainerColor = Color.Black.copy(alpha = 0.45f)
                        )
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = roomOrLink,
                            onValueChange = { roomOrLink = it },
                            leadingIcon = { Icon(Icons.Default.Tag, null, tint = StudioColors.Aqua, modifier = Modifier.size(18.dp)) },
                            trailingIcon = {
                                if (roomOrLink.isEmpty()) {
                                    Icon(
                                        imageVector = Icons.Default.ContentPaste,
                                        contentDescription = "Dán",
                                        tint = StudioColors.Aqua,
                                        modifier = Modifier
                                            .size(18.dp)
                                            .clickable {
                                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim()?.let {
                                                    roomOrLink = it
                                                }
                                            }
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Xóa",
                                        tint = Color.Gray,
                                        modifier = Modifier
                                            .size(18.dp)
                                            .clickable { roomOrLink = "" }
                                    )
                                }
                            },
                            placeholder = { Text("ID / Link", fontSize = 13.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1.4f),
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = StudioColors.Aqua,
                                unfocusedBorderColor = Color.White.copy(alpha = 0.15f),
                                focusedContainerColor = Color.Black.copy(alpha = 0.45f),
                                unfocusedContainerColor = Color.Black.copy(alpha = 0.45f)
                            )
                        )

                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            leadingIcon = { Icon(Icons.Default.Lock, null, tint = StudioColors.Gold, modifier = Modifier.size(16.dp)) },
                            placeholder = { Text("MK", fontSize = 13.sp) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = StudioColors.Gold,
                                unfocusedBorderColor = Color.White.copy(alpha = 0.15f),
                                focusedContainerColor = Color.Black.copy(alpha = 0.45f),
                                unfocusedContainerColor = Color.Black.copy(alpha = 0.45f)
                            )
                        )
                    }

                    Button(
                        onClick = {
                            val finalName = nameInput.trim().ifEmpty { "Đồng đội" }
                            nameInput = finalName
                            renameInput = finalName
                            vm.connect(roomOrLink, password, finalName)
                        },
                        enabled = roomOrLink.trim().isNotEmpty(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = StudioColors.Gold,
                            contentColor = Color.Black
                        )
                    ) {
                        Icon(Icons.Default.PlayArrow, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Vào Phòng", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                }
            }

            if (vm.message.isNotEmpty() && vm.message != "Dán link hoặc ID phòng để xem.") {
                Text(
                    text = vm.message,
                    color = StudioColors.Aqua,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        } else {
            StudioCard(accent = StudioColors.Aqua) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = renameInput,
                            onValueChange = { renameInput = it },
                            leadingIcon = { Icon(Icons.Default.Person, null, tint = StudioColors.Gold, modifier = Modifier.size(18.dp)) },
                            placeholder = { Text("Tên của bạn...", fontSize = 14.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = StudioColors.Gold,
                                unfocusedBorderColor = StudioColors.Gold.copy(alpha = 0.3f),
                                focusedContainerColor = Color.Black.copy(alpha = 0.45f),
                                unfocusedContainerColor = Color.Black.copy(alpha = 0.45f)
                            )
                        )
                        val trimmed = renameInput.trim()
                        val canSave = trimmed.isNotEmpty() && trimmed != vm.viewerName
                        Button(
                            onClick = { vm.rename(trimmed) },
                            enabled = canSave,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (canSave) StudioColors.Aqua else Color.Gray.copy(alpha = 0.4f),
                                contentColor = Color.Black
                            )
                        ) {
                            Text("Lưu tên", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = onEnterPiP,
                            enabled = vm.hasFrame,
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = StudioColors.Aqua,
                                contentColor = Color.Black
                            )
                        ) {
                            Icon(Icons.Default.PictureInPictureAlt, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Cửa Sổ Map", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        }

                        Row(
                            modifier = Modifier
                                .height(46.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFFEF4444).copy(alpha = 0.15f))
                                .border(1.dp, Color(0xFFEF4444).copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                                .clickable { vm.stop() }
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Close, null, tint = Color(0xFFEF4444), modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Rời", color = Color(0xFFEF4444), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(max = 260.dp)
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black)
                        .border(1.dp, StudioColors.Aqua.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                ) {
                    WebRTCVideoView(
                        track = vm.currentVideoTrack,
                        onFirstFrame = { vm.markFirstFrameRendered() },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (vm.hasFrame) StudioColors.LiveGreen else Color(0xFFFFA500))
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = vm.message,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (vm.hasFrame) StudioColors.LiveGreen else StudioColors.Aqua
                    )
                }

                if (vm.stats.isNotEmpty()) {
                    Text(
                        text = vm.stats,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color.White.copy(alpha = 0.65f)
                    )
                }
            }
        }

        HeroBanner()
    }
}

@Composable
fun WebRTCVideoView(
    track: VideoTrack?,
    onFirstFrame: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val renderer = remember {
        SurfaceViewRenderer(context).apply {
            init(LivePeer.getEglBase().eglBaseContext, object : RendererCommon.RendererEvents {
                override fun onFirstFrameRendered() {
                    mainHandler.post { onFirstFrame() }
                }
                override fun onFrameResolutionChanged(w: Int, h: Int, rotation: Int) {}
            })
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setEnableHardwareScaler(true)
            setMirror(false)
        }
    }

    DisposableEffect(track) {
        if (track != null) {
            runCatching { track.addSink(renderer) }
        } else {
            runCatching { renderer.clearImage() }
        }
        onDispose {
            if (track != null) {
                runCatching { track.removeSink(renderer) }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { renderer.release() }
        }
    }

    AndroidView(
        factory = { renderer },
        modifier = modifier
    )
}
