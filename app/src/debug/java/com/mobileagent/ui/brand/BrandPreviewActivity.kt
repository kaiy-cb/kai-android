package com.mobileagent.ui.brand

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 品牌方案预览页（给用户挑选名字 + 图标用，不是正式入口）。
 * 启动：adb shell am start -n com.mobileagent/.ui.brand.BrandPreviewActivity
 */
class BrandPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { BrandList() } }
    }
}

private data class Concept(
    val name: String,
    val en: String,
    val tagline: String,
    val bg: Color,
    val icon: Int? = null,
    val seal: String? = null,
    val sealColor: Color = Color(0xFFB23A2E),
)

private val CONCEPTS = listOf(
    Concept("机长", "Captain", "你手机里的机长：掌舵、发令、把事情办完", Color(0xFF0B2545), icon = com.mobileagent.R.drawable.ic_brand_captain),
    Concept("爪子", "Claw", "伸爪就干：自己找工具、自己配环境", Color(0xFF101820), icon = com.mobileagent.R.drawable.ic_brand_claw),
    Concept("灵机", "Wit", "灵机一动就办好了（灵机 + 机器）", Color(0xFF1B1035), icon = com.mobileagent.R.drawable.ic_brand_spark),
    Concept("应手", "Handy", "得心应手：你说一句，它顺手做完", Color(0xFF10233A), icon = com.mobileagent.R.drawable.ic_brand_shield),
    Concept("掌事", "Steward", "掌上管事：印章风，有中国味、显高级", Color(0xFFF5F0E6), seal = "掌"),
)

@Composable
private fun BrandList() {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text("品牌方案（挑一个）", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    "图标 = 启动器里的样子（圆角方遮罩预览）；名字 = 桌面显示名",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            items(CONCEPTS) { c -> BrandCard(c) }
        }
    }
}

@Composable
private fun BrandCard(c: Concept) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(76.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(c.bg),
                contentAlignment = Alignment.Center,
            ) {
                if (c.icon != null) {
                    Image(
                        painter = painterResource(c.icon),
                        contentDescription = null,
                        modifier = Modifier.size(76.dp),
                    )
                } else {
                    Text(
                        c.seal.orEmpty(),
                        color = Color.White,
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Serif,
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
            Column {
                Text(c.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(c.en, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(
                    c.tagline,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
