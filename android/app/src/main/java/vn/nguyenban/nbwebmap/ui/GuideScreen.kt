package vn.nguyenban.nbwebmap.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun GuideScreen() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        StudioHeader(statusText = "Hướng dẫn", active = true)

        StudioCard(accent = StudioColors.Gold) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Ma Giáo - Thắng Bại Tại Map (Android & iOS)",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = StudioColors.Gold
                )
                Text(
                    text = "1. Máy phát (Android hoặc iPhone): Bấm TẠO PHÒNG (có thể đặt mật khẩu hoặc để trống).\n\n" +
                        "2. Bấm CHIA SẺ gửi link cho đồng đội hoặc đọc Mã Phòng 5 ký tự.\n\n" +
                        "3. Bấm BẬT PHÁT RADAR và đồng ý quay màn hình, sau đó mở Liên Quân Mobile.\n\n" +
                        "4. Máy xem (Android hoặc iPhone): Vào tab Xem / PiP → nhập tên → dán Link hoặc Mã Phòng → bấm Vào Phòng → bấm Cửa Sổ Map để bật PiP 1:1 nổi đè lên game.\n\n" +
                        "5. Khi chơi xong quay lại app bấm DỪNG PHÁT.",
                    fontSize = 14.sp,
                    lineHeight = 22.sp,
                    color = Color.White.copy(alpha = 0.9f)
                )
            }
        }

        HeroBanner()
    }
}
