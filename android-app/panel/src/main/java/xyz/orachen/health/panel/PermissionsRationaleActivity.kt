package xyz.orachen.health.panel

import android.app.AlertDialog
import android.os.Bundle
import androidx.activity.ComponentActivity

/**
 * Health Connect requires an exported activity that explains how health data is used.
 * It is opened from the Health Connect permission screen (privacy policy link).
 */
class PermissionsRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AlertDialog.Builder(this)
            .setTitle("Health Connect 数据使用说明")
            .setMessage(
                "Health Panel 仅在本机读取你已解密的华为运动健康数据。" +
                    "只有在你主动授权后，应用才会把步数、距离、活动能量、心率、静息心率、HRV、" +
                    "血氧、呼吸频率、体温、睡眠、训练、体重与体脂等记录写入系统 Health Connect。" +
                    "\n\n所有数据都保留在你的设备上，不会上传到任何服务器。" +
                    "你可以随时在系统 Health Connect 设置中撤销授权或删除已写入的记录。",
            )
            .setPositiveButton("知道了") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }
}
