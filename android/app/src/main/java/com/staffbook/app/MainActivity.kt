package com.staffbook.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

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
    private var latestBase64: String? = null
    private var locations = mutableListOf<Triple<Double, Double, Double>>()

    private lateinit var loginLayout: LinearLayout
    private lateinit var appLayout: LinearLayout
    private lateinit var statusText: TextView

    private val CAMERA_REQUEST = 1001
    private val PERM_REQUEST = 1002

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Check/request permissions
        val perms = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (perms.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
            ActivityCompat.requestPermissions(this, perms, PERM_REQUEST)
        }

        // Build UI
        val scroll = ScrollView(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(40, 40, 40, 40)
        scroll.addView(root)

        // Login section
        loginLayout = LinearLayout(this)
        loginLayout.orientation = LinearLayout.VERTICAL
        val userInput = EditText(this).apply { hint = "Username" }
        val passInput = EditText(this).apply { hint = "Password"; inputType = 0x81 }
        val loginBtn = Button(this).apply { text = "Login" }
        val loginMsg = TextView(this)
        loginLayout.addView(userInput)
        loginLayout.addView(passInput)
        loginLayout.addView(loginBtn)
        loginLayout.addView(loginMsg)
        root.addView(loginLayout)

        // App section (hidden initially)
        appLayout = LinearLayout(this)
        appLayout.orientation = LinearLayout.VERTICAL
        appLayout.visibility = View.GONE

        val checkInBtn = Button(this).apply { text = "✅ Check In" }
        val checkOutBtn = Button(this).apply { text = "🚪 Check Out" }
        statusText = TextView(this).apply { text = "Ready." }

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
                        staffId = res.getString("staff_id")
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

        checkInBtn.setOnClickListener {
            currentAction = "in"
            latestBase64 = null
            takePhoto()
        }

        checkOutBtn.setOnClickListener {
            currentAction = "out"
            latestBase64 = null
            takePhoto()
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
                        locations.add(Triple(o.getDouble("lat"), o.getDouble("lng"), o.getDouble("radiusKm")))
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun takePhoto() {
        val file = File(getExternalFilesDir(null), "selfie_${System.currentTimeMillis()}.jpg")
        currentPhotoFile = file
        val uri = FileProvider.getUriForFile(this, "com.staffbook.app.fileprovider", file)
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri)
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        startActivityForResult(intent, CAMERA_REQUEST)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CAMERA_REQUEST && resultCode == RESULT_OK) {
            val file = currentPhotoFile ?: return
            val bitmap = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 70, baos)
            val base64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            latestBase64 = base64

            // Get location
            val loc = getBestLocation()
            if (loc == null) {
                Toast.makeText(this, "Location not available", Toast.LENGTH_LONG).show()
                return
            }

            // Geo-fence check
            var inside = false
            for (t in locations) {
                val d = haversine(loc.latitude, loc.longitude, t.first, t.second)
                if (d <= t.third) inside = true
            }
            if (!inside) {
                Toast.makeText(this, "Outside office geo-fence", Toast.LENGTH_LONG).show()
                return
            }

            submitCheckin(base64, loc)
        }
    }

    private fun getBestLocation(): Location? {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val providers = lm.getProviders(true)
        var best: Location? = null
        for (p in providers) {
            val l = lm.getLastKnownLocation(p) ?: continue
            if (best == null || l.accuracy < best.accuracy) best = l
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

    private fun submitCheckin(base64: String, loc: Location) {
        statusText.text = "Uploading…"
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
                    put("face_distance", "0")
                }
                val res = postJson(payload)
                runOnUiThread {
                    if (res.optBoolean("success")) {
                        statusText.text = if (currentAction == "in") "Checked in ✓" else "Checked out ✓"
                    } else {
                        statusText.text = "❌ " + res.optString("error", "Failed")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { statusText.text = "Error: ${e.message}" }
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
}
