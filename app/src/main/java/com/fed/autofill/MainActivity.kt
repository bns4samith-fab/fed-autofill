package com.fed.autofill

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity() {

    companion object {
        const val START_URL = "https://fdedomestic.com/client/"
        const val MODEL = "claude-sonnet-5-5"
        const val REQ_PHOTO = 101
        const val PROMPT = "This is a photo of a parcel with a Fardar Express sticker " +
            "(barcode text like CCP10755934) and a handwritten delivery address. " +
            "Return ONLY a JSON object, no other text, with keys: " +
            "waybill (digits only, the number after CCP), name, phone1, phone2, address, city. " +
            "Phone numbers digits only. 'city' is the last town/city in the address; " +
            "'address' is everything before it. Use empty string for anything missing."

        // Runs inside the page. No dollar signs here (Kotlin raw string).
        const val FILL_JS = """
async function(d){
  var sleep=function(ms){return new Promise(function(r){setTimeout(r,ms)})};
  function setVal(el,v){
    if(!el||!v) return;
    var p = el.tagName==='SELECT'?HTMLSelectElement:(el.tagName==='TEXTAREA'?HTMLTextAreaElement:HTMLInputElement);
    Object.getOwnPropertyDescriptor(p.prototype,'value').set.call(el,v);
    el.dispatchEvent(new Event('input',{bubbles:true}));
    el.dispatchEvent(new Event('change',{bubbles:true}));
  }
  function ph(t){return document.querySelector('input[placeholder="'+t+'"],textarea[placeholder="'+t+'"]');}
  var w=ph('Waybill ID');
  if(!w){Android.msg('Open the Existing CCP / CRE Parcel page first');return;}
  setVal(w,d.waybill);
  var go=[].slice.call(document.querySelectorAll('button')).find(function(b){return b.textContent.trim()==='Go';});
  if(go) go.click();
  await sleep(1500);
  for(var i=0;i<40&&!ph('Recipient Name');i++) await sleep(300);
  if(!ph('Recipient Name')){Android.msg('Parcel details did not load');return;}
  setVal(ph('Recipient Name'),d.name);
  setVal(ph('Recipient Contact No 1'),d.phone1);
  setVal(ph('Recipient Contact No 2'),d.phone2);
  setVal(ph('Recipient Address'),d.address);
  setVal(ph('Recipient City'),d.city);
  Android.msg('Filled. Add weight, description, amount, then Submit.');
}
"""
    }

    private lateinit var web: WebView
    private lateinit var status: TextView
    private var photoUri: Uri? = null

    inner class Bridge {
        @JavascriptInterface
        fun msg(t: String) {
            runOnUiThread { setStatus(t) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val scan = Button(this).apply {
            text = "Scan parcel"
            setOnClickListener { startScan() }
        }
        val key = Button(this).apply {
            text = "API key"
            setOnClickListener { askKey() }
        }
        bar.addView(scan, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f))
        bar.addView(key, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        status = TextView(this).apply { setPadding(24, 8, 24, 8); text = "Ready" }

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Android")
        CookieManager.getInstance().setAcceptCookie(true)
        web.loadUrl(START_URL)

        root.addView(bar, LinearLayout.LayoutParams(match, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(status, LinearLayout.LayoutParams(match, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(web, LinearLayout.LayoutParams(match, 0, 1f))
        setContentView(root)
    }

    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    private fun setStatus(t: String) {
        status.text = t
        Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
    }

    private fun prefs() = getSharedPreferences("fed", MODE_PRIVATE)

    private fun askKey() {
        val input = EditText(this).apply {
            hint = "sk-ant-..."
            setText(prefs().getString("key", ""))
        }
        AlertDialog.Builder(this)
            .setTitle("Anthropic API key")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                prefs().edit().putString("key", input.text.toString().trim()).apply()
                setStatus("Key saved")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startScan() {
        if (prefs().getString("key", "").isNullOrEmpty()) {
            askKey(); return
        }
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "parcel_" + System.currentTimeMillis() + ".jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        }
        photoUri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
        val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivityForResult(i, REQ_PHOTO)
        } catch (e: Exception) {
            setStatus("No camera app found")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PHOTO || resultCode != RESULT_OK) return
        val uri = photoUri ?: return
        setStatus("Reading parcel...")
        Thread {
            try {
                val b64 = encodePhoto(uri)
                val d = readParcel(b64)
                runOnUiThread {
                    setStatus("Filling form...")
                    web.evaluateJavascript("(" + FILL_JS + ")(" + d.toString() + ");", null)
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus("Error: " + (e.message ?: e.toString())) }
            }
        }.start()
    }

    private fun encodePhoto(uri: Uri): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        val sample = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 1600)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw Exception("Could not read photo")
        val orient = contentResolver.openInputStream(uri)!!.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
        val deg = when (orient) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (deg != 0f) {
            val m = Matrix().apply { postRotate(deg) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun readParcel(b64: String): JSONObject {
        val content = JSONArray()
            .put(JSONObject().put("type", "image").put("source",
                JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", b64)))
            .put(JSONObject().put("type", "text").put("text", PROMPT))
        val body = JSONObject()
            .put("model", MODEL)
            .put("max_tokens", 500)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))

        val conn = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 20000
        conn.readTimeout = 60000
        conn.doOutput = true
        conn.setRequestProperty("content-type", "application/json")
        conn.setRequestProperty("x-api-key", prefs().getString("key", ""))
        conn.setRequestProperty("anthropic-version", "2023-06-01")
        conn.outputStream.use { it.write(body.toString().toByteArray()) }

        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            .bufferedReader().use { it.readText() }
        if (code !in 200..299) throw Exception("API $code: " + text.take(200))

        var answer = JSONObject(text).getJSONArray("content").getJSONObject(0).getString("text")
        answer = answer.replace("```json", "").replace("```", "").trim()
        val d = JSONObject(answer)
        d.put("waybill", d.optString("waybill").filter { it.isDigit() })
        if (d.getString("waybill").isEmpty()) throw Exception("Waybill not found in photo")
        return d
    }
}
