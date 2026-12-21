package com.staffbook.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.tensorflow.lite.Interpreter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private val URL = "https://script.google.com/macros/s/AKfycbwj_bPJgY9VkXrIBvici6U6DdhmH6Zz6qMIqdnF1rIbUfVLqrODll6BLh0CGuql-05a/exec"
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private var token = ""
    private var staffId = ""
    private var staffName = ""
    private var currentPhotoFile: File? = null
    private var currentAction = "in"
    private var locations = mutableListOf<Triple<Double, Double, Double>>()
    private var interpreter: Interpreter? = null

    private lateinit var loginLayout: LinearLayout
    private lateinit var appLayout: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var loginMsg: TextView

    private val CAMERA_REQUEST = 1001
    private val ENROLL_REQUEST = 1002
    private val PERM_REQUEST = 1003

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val perms = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (perms.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
            ActivityCompat.requestPermissions(this, perms, PERM_REQUEST)
        }

        loadInterpreter()

        val scroll = ScrollView(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(48, 64, 48, 48)
        scroll.addView(root)

        loginLayout = LinearLayout(this)
        loginLayout.orientation = LinearLayout.VERTICAL

        val title = TextView(this).apply {
            text = "StaffBook Login"
            textSize = 22f
            setPadding(0, 0, 0, 32)
        }
        val userInput = EditText(this).apply { hint = "Username" }
        val passInput = EditText(this).apply {
            hint = "Password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val loginBtn = Button(this).apply { text = "Login" }
        loginMsg = TextView(this).apply { setPadding(0, 16, 0, 0) }

        loginLayout.addView(title)
        loginLayout.addView(userInput)
        loginLayout.addView(passInput)
        loginLayout.addView(loginBtn)
        loginLayout.addView(loginMsg)
        root.addView(loginLayout)

        appLayout = LinearLayout(this)
        appLayout.orientation = LinearLayout.VERTICAL
        appLayout.visibility = View.GONE

        val enrollBtn = Button(this).apply { text = "Enroll Face (first time)" }
        val checkInBtn = Button(this).apply { text = "Check In (Face + GPS)" }
        val checkOutBtn = Button(this).apply { text = "Check Out (Face + GPS)" }
        statusText = TextView(this).apply {
            text = "Ready"
            textSize = 16f
            setPadding(0, 32, 0, 0)
        }

        appLayout.addView(enrollBtn)
        appLayout.addView(checkInBtn)
        appLayout.addView(checkOutBtn)
        appLayout.addView(statusText)
        root.addView(appLayout)

        setContentView(scroll)

        loginBtn.setOnClickListener {
            val u = userInput.text.toString().trim()
            val p = passInput.text.toString()
            if (u.isEmpty() || p.isEmpty()) {
                loginMsg.text = "Enter username and password"
                return@setOnClickListener
            }
            loginMsg.text = "Logging in…"
            Thread {
                try {
                    val payload = JSONObject().apply {
                        put("action", "login")
                        put("username", u)
                        put("password", p)
                    }
                    val res = postJson(payload)
                    if (res.has("token")) {
                        token = res.getString("token")
                        staffId = res.optString("staff_id", "")
                        staffName = res.optString("name", u)
                        runOnUiThread {
                            loginLayout.visibility = View.GONE
                            appLayout.visibility = View.VISIBLE
                            statusText.text = "Logged in as $staffName"
                        }
                        loadSettings()
                    } else {
                        runOnUiThread { loginMsg.text = res.optString("error", "Login failed") }
                    }
                } catch (e: Exception) {
                    runOnUiThread { loginMsg.text = "Error: ${e.message}" }
                }
            }.start()
        }

        enrollBtn.setOnClickListener { takePhoto(ENROLL_REQUEST) }
        checkInBtn.setOnClickListener {
            currentAction = "in"
            takePhoto(CAMERA_REQUEST)
        }
        checkOutBtn.setOnClickListener {
            currentAction = "out"
            takePhoto(CAMERA_REQUEST)
        }
    }

    private fun loadInterpreter() {
        try {
            val fd = assets.openFd("mobilefacenet.tflite")
            val fis = FileInputStream(fd.fileDescriptor)
            val channel = fis.channel
            val buffer: MappedByteBuffer = channel.map(
                FileChannel.MapMode.READ_ONLY,
                fd.startOffset,
                fd.declaredLength
            )
            interpreter = Interpreter(buffer)
        } catch (e: Exception) {
            Toast.makeText(this, "Model load failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun loadSettings() {
        Thread {
            try {
                val payload = JSONObject().apply {
                    put("action", "get_settings")
                    put("token", token)
                }
                val res = postJson(payload)
                val s = res.optJSONObject("settings")
                val locs = s?.optJSONArray("locations")
                locations.clear()
                if (locs != null) {
                    for (i in 0 until locs.length()) {
                        val o = locs.getJSONObject(i)
                        locations.add(
                            Triple(
                                o.optDouble("lat", 0.0),
                                o.optDouble("lng", 0.0),
                                o.optDouble("radiusKm", 0.2)
                            )
                        )
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun takePhoto(requestCode: Int) {
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Camera permission missing", Toast.LENGTH_SHORT).show()
                return
            }
            val file = File(getExternalFilesDir(null), "selfie_${System.currentTimeMillis()}.jpg")
            currentPhotoFile = file
            val uri = FileProvider.getUriForFile(this, "com.staffbook.app.fileprovider", file)
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            intent.putExtra(MediaStore.EXTRA_OUTPUT, uri)
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            startActivityForResult(intent, requestCode)
        } catch (e: Exception) {
            Toast.makeText(this, "Camera error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val file = currentPhotoFile ?: return

        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
        var bitmap = BitmapFactory.decodeFile(file.absolutePath, opts)
        if (bitmap == null) bitmap = BitmapFactory.decodeFile(file.absolutePath)
        if (bitmap == null) return

        if (bitmap.width > 1024 || bitmap.height > 1024) {
            val scale = 1024f / Math.max(bitmap.width, bitmap.height)
            bitmap = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt(),
                (bitmap.height * scale).toInt(),
                true
            )
        }

        when (requestCode) {
            ENROLL_REQUEST -> enrollFace(bitmap)
            CAMERA_REQUEST -> verifyAndSubmit(bitmap)
        }
    }

    private fun enrollFace(bitmap: Bitmap) {
        runOnUiThread { statusText.text = "Detecting face…" }
        detectAndEmbed(bitmap) { embedding ->
            if (embedding == null) {
                runOnUiThread { statusText.text = "❌ No face detected" }
                return@detectAndEmbed
            }
            getSharedPreferences("face", Context.MODE_PRIVATE)
                .edit()
                .putString("enrolled", floatArrayToJson(embedding))
                .apply()
            runOnUiThread { statusText.text = "✅ Face enrolled on this phone" }
        }
    }

    private fun verifyAndSubmit(bitmap: Bitmap) {
        runOnUiThread { statusText.text = "Verifying face…" }
        val enrolledStr = getSharedPreferences("face", Context.MODE_PRIVATE)
            .getString("enrolled", null)
        if (enrolledStr == null) {
            runOnUiThread { statusText.text = "❌ Enroll face first" }
            return
        }
        val enrolled = jsonToFloatArray(enrolledStr)

        detectAndEmbed(bitmap) { embedding ->
            if (embedding == null) {
                runOnUiThread { statusText.text = "❌ No face detected" }
                return@detectAndEmbed
            }
            val distance = euclideanDistance(enrolled, embedding)
            if (distance > 0.75f) {
                runOnUiThread { statusText.text = "❌ Face mismatch (${"%.2f".format(distance)})" }
                return@detectAndEmbed
            }

            val loc = getBestLocation()
            if (loc == null) {
                runOnUiThread { statusText.text = "❌ No GPS location. Turn on location." }
                return@detectAndEmbed
            }

            var inside = locations.isEmpty()
            for (t in locations) {
                val d = haversine(loc.latitude, loc.longitude, t.first, t.second)
                if (d <= t.third) inside = true
            }
            if (!inside) {
                runOnUiThread { statusText.text = "❌ Outside office geo-fence" }
                return@detectAndEmbed
            }

            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 70, baos)
            val base64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

            submitCheckin(base64, loc, distance)
        }
    }

    private fun detectAndEmbed(bitmap: Bitmap, cb: (FloatArray?) -> Unit) {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.2f)
            .build()
        val detector = FaceDetection.getClient(options)
        val image = InputImage.fromBitmap(bitmap, 0)

        detector.process(image)
            .addOnSuccessListener { faces ->
                if (faces.isEmpty()) {
                    cb(null)
                    return@addOnSuccessListener
                }
                val box = faces[0].boundingBox
                val left = Math.max(0, box.left)
                val top = Math.max(0, box.top)
                val w = Math.min(box.width(), bitmap.width - left)
                val h = Math.min(box.height(), bitmap.height - top)
                if (w <= 0 || h <= 0) {
                    cb(null)
                    return@addOnSuccessListener
                }
                val crop = Bitmap.createBitmap(bitmap, left, top, w, h)
                val resized = Bitmap.createScaledBitmap(crop, 112, 112, true)
                cb(runModel(resized))
            }
            .addOnFailureListener { cb(null) }
    }

    private fun runModel(bitmap: Bitmap): FloatArray? {
        val itp = interpreter ?: return null
        return try {
            val input = ByteBuffer.allocateDirect(1 * 112 * 112 * 3 * 4).order(ByteOrder.nativeOrder())
            val pixels = IntArray(112 * 112)
            bitmap.getPixels(pixels, 0, 112, 0, 0, 112, 112)
            for (p in pixels) {
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                input.putFloat((r - 127.5f) / 128f)
                input.putFloat((g - 127.5f) / 128f)
                input.putFloat((b - 127.5f) / 128f)
            }
            input.rewind()
            val output = Array(1) { FloatArray(128) }
            itp.run(input, output)
            output[0]
        } catch (e: Exception) {
            null
        }
    }

    private fun getBestLocation(): Location? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) return null

        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        var best: Location? = null
        for (p in lm.getProviders(true)) {
            val l = lm.getLastKnownLocation(p) ?: continue
            if (best == null || l.accuracy < best.accuracy) best = l
        }
        if (best == null) {
            try {
                val provider = if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER))
                    LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
                best = lm.getLastKnownLocation(provider)
            } catch (_: Exception) {}
        }
        return best
    }

    private fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
                Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
                Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return r * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    }

    private fun submitCheckin(base64: String, loc: Location, distance: Float) {
        runOnUiThread { statusText.text = "Uploading…" }
        Thread {
            try {
                val payload = JSONObject().apply {
                    put("action", "checkin")
                    put("token", token)
                    put("check_action", currentAction)
                    put("lat", loc.latitude.toString())
                    put("lng", loc.longitude.toString())
                    put("accuracy", loc.accuracy.toInt().toString())
                    put("selfie_base64", base64)
                    put("face_distance", "%.3f".format(distance))
                }
                val res = postJson(payload)
                runOnUiThread {
                    if (res.optBoolean("success")) {
                        statusText.text = if (currentAction == "in")
                            "Checked in ✓ (face ${"%.2f".format(distance)})"
                        else "Checked out ✓"
                    } else {
                        statusText.text = "❌ " + res.optString("error", "Failed")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { statusText.text = "Network error: ${e.message}" }
            }
        }.start()
    }

    private fun postJson(payload: JSONObject): JSONObject {
        val body = payload.toString().toRequestBody("text/plain;charset=utf-8".toMediaType())
        val req = Request.Builder().url(URL).post(body).build()
        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string() ?: "{}"
            return JSONObject(bodyStr)
        }
    }

    private fun floatArrayToJson(arr: FloatArray): String {
        val sb = StringBuilder("[")
        for (i in arr.indices) {
            if (i > 0) sb.append(",")
            sb.append(arr[i])
        }
        sb.append("]")
        return sb.toString()
    }

    private fun jsonToFloatArray(json: String): FloatArray {
        val parts = json.replace("[", "").replace("]", "").split(",")
        val out = FloatArray(parts.size)
        for (i in parts.indices) out[i] = parts[i].toFloat()
        return out
    }

    private fun euclideanDistance(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) {
            val d = a[i] - b[i]
            sum += d * d
        }
        return Math.sqrt(sum.toDouble()).toFloat()
    }
}
