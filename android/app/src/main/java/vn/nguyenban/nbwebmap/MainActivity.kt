package vn.nguyenban.nbwebmap

import android.Manifest
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import vn.nguyenban.nbwebmap.service.ScreenBroadcastService
import vn.nguyenban.nbwebmap.ui.GuideScreen
import vn.nguyenban.nbwebmap.ui.HostScreen
import vn.nguyenban.nbwebmap.ui.HostViewModel
import vn.nguyenban.nbwebmap.ui.StudioColors
import vn.nguyenban.nbwebmap.ui.StudioTheme
import vn.nguyenban.nbwebmap.ui.ViewerScreen
import vn.nguyenban.nbwebmap.ui.ViewerViewModel

class MainActivity : ComponentActivity() {
    private val hostVm: HostViewModel by viewModels()
    private val viewerVm: ViewerViewModel by viewModels()

    private var selectedTab by mutableIntStateOf(0)
    private var isInPiP by mutableStateOf(false)

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val intent = Intent(this, ScreenBroadcastService::class.java).apply {
                    action = ScreenBroadcastService.ACTION_START
                    putExtra(ScreenBroadcastService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenBroadcastService.EXTRA_RESULT_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, intent)
            } else {
                hostVm.message = "Bạn cần cấp quyền ghi màn hình để phát Mini-Map."
            }
        }

    private val notificationPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            launchScreenCapturePrompt()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isInPiP = isInPictureInPictureMode

        setContent {
            StudioTheme {
                if (isInPiP && selectedTab == 1) {
                    ViewerScreen(
                        vm = viewerVm,
                        inPictureInPicture = true,
                        onEnterPiP = {}
                    )
                } else {
                    Scaffold(
                        containerColor = Color.Transparent,
                        bottomBar = {
                            NavigationBar(
                                containerColor = StudioColors.Panel,
                                contentColor = StudioColors.Aqua
                            ) {
                                NavigationBarItem(
                                    selected = selectedTab == 0,
                                    onClick = { selectedTab = 0 },
                                    icon = { Icon(Icons.Default.Sensors, null) },
                                    label = { Text("Phát") },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = StudioColors.Aqua,
                                        selectedTextColor = StudioColors.Aqua,
                                        indicatorColor = StudioColors.Aqua.copy(alpha = 0.14f)
                                    )
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 1,
                                    onClick = { selectedTab = 1 },
                                    icon = { Icon(Icons.Default.PictureInPictureAlt, null) },
                                    label = { Text("Xem / PiP") },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = StudioColors.Aqua,
                                        selectedTextColor = StudioColors.Aqua,
                                        indicatorColor = StudioColors.Aqua.copy(alpha = 0.14f)
                                    )
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 2,
                                    onClick = { selectedTab = 2 },
                                    icon = { Icon(Icons.Default.HelpOutline, null) },
                                    label = { Text("Hướng dẫn") },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = StudioColors.Aqua,
                                        selectedTextColor = StudioColors.Aqua,
                                        indicatorColor = StudioColors.Aqua.copy(alpha = 0.14f)
                                    )
                                )
                            }
                        }
                    ) { innerPadding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.linearGradient(
                                        listOf(StudioColors.Background, StudioColors.BackgroundMid, StudioColors.Background)
                                    )
                                )
                                .padding(innerPadding)
                        ) {
                            when (selectedTab) {
                                0 -> HostScreen(
                                    vm = hostVm,
                                    onRequestStartBroadcast = { requestStartBroadcast() },
                                    onStopBroadcast = { stopBroadcastService() }
                                )
                                1 -> ViewerScreen(
                                    vm = viewerVm,
                                    inPictureInPicture = false,
                                    onEnterPiP = { enterSquarePiP() }
                                )
                                else -> GuideScreen()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun requestStartBroadcast() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchScreenCapturePrompt()
    }

    private fun launchScreenCapturePrompt() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun stopBroadcastService() {
        val stopIntent = Intent(this, ScreenBroadcastService::class.java).apply {
            action = ScreenBroadcastService.ACTION_STOP
        }
        startService(stopIntent)
    }

    private fun enterSquarePiP() {
        if (!viewerVm.hasFrame) {
            viewerVm.message = "Đợi có hình trước khi bật PiP."
            return
        }
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(1, 1))
            .build()
        enterPictureInPictureMode(params)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (selectedTab == 1 && viewerVm.connected && viewerVm.hasFrame && !isInPictureInPictureMode) {
            enterSquarePiP()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPiP = isInPictureInPictureMode
        viewerVm.pipActive = isInPictureInPictureMode
    }
}
