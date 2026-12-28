package top.wxip.gpslink

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.ResultPoint
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView

/**
 * 扫码页。
 *
 * 只负责取景与回调，解析交给 [top.wxip.gpslink.core.ConnectCode]，
 * 连接动作交回 MainActivity —— 这样扫码页不需要知道任何业务状态。
 *
 * 摄像头有两个常见坑，这里都兜住了：
 *  1. Android 6.0+ 打开相机前必须拿到 CAMERA 运行时权限，否则黑屏/无回调（老版本只申请了
 *     定位权限，没申请相机权限，用户点了扫码什么都不发生）；
 *  2. 车机/部分平板根本没有摄像头，此时给出明确提示并直接退回，而不是抛异常。
 */
class ScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_RAW = "raw"
        const val EXTRA_HINT = "hint"
    }

    private var barcodeView: DecoratedBarcodeView? = null
    private var handled = false
    private var resumed = false
    private var cameraGranted = false

    private val callback = object : BarcodeCallback {
        override fun barcodeResult(result: BarcodeResult) {
            // 相机回调可能连续触发，只认第一帧，否则会重复 startActivity
            if (handled) return
            handled = true
            setResult(
                RESULT_OK,
                Intent().putExtra(EXTRA_RAW, result.text)
            )
            finish()
        }

        override fun possibleResultPoints(resultPoints: MutableList<ResultPoint>?) = Unit
    }

    private val cameraPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        cameraGranted = granted
        if (granted) {
            startPreview()
        } else {
            barcodeView?.setStatusText("未授予相机权限，无法扫码")
            Toast.makeText(
                this,
                "需要相机权限才能扫码：请在系统设置 → 应用 → 权限里开启相机",
                Toast.LENGTH_LONG
            ).show()
            setResult(RESULT_CANCELED)
            // 留一点时间让用户看清提示再退出
            window.decorView.postDelayed({ if (!isFinishing) finish() }, 1400L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = layoutInflater.inflate(R.layout.activity_scan, null)
        setContentView(root)
        val view = root.findViewById<DecoratedBarcodeView>(R.id.barcode)
        barcodeView = view
        view.setStatusText(intent.getStringExtra(EXTRA_HINT)?.takeIf { it.isNotBlank() } ?: "对准二维码")

        // 没有任何摄像头（多数车机）：直接提示，不去碰 Camera API
        val hasCamera = try {
            packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        } catch (_: Throwable) {
            false
        }
        if (!hasCamera) {
            view.setStatusText("本机没有摄像头，无法扫码")
            Toast.makeText(this, "本机没有摄像头：请让另一台设备显示二维码，用有摄像头的设备来扫", Toast.LENGTH_LONG).show()
            setResult(RESULT_CANCELED)
            window.decorView.postDelayed({ if (!isFinishing) finish() }, 1400L)
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            cameraGranted = true
            startPreview()
        } else {
            view.setStatusText("需要相机权限…")
            cameraPerm.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startPreview() {
        val view = barcodeView ?: return
        if (handled) return
        view.decodeContinuous(callback)
        if (resumed) {
            try {
                view.resume()
            } catch (_: Throwable) {
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (cameraGranted) {
            try {
                barcodeView?.resume()
            } catch (_: Throwable) {
            }
        }
    }

    override fun onPause() {
        resumed = false
        if (cameraGranted) {
            try {
                barcodeView?.pause()
            } catch (_: Throwable) {
            }
        }
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        setResult(RESULT_CANCELED)
        finish()
    }
}
