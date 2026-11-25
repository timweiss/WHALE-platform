package de.mimuc.senseeverything.api

import android.content.Context
import com.android.volley.DefaultRetryPolicy
import com.android.volley.NetworkResponse
import com.android.volley.ParseError
import com.android.volley.Request
import com.android.volley.RequestQueue
import com.android.volley.Response
import com.android.volley.toolbox.HttpHeaderParser
import com.android.volley.toolbox.HurlStack
import com.android.volley.toolbox.StringRequest
import com.android.volley.toolbox.Volley
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MultipartBody
import okio.Buffer
import java.nio.charset.Charset
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

class ApiClient private constructor(context: Context) {
    private val requestQueue: RequestQueue = Volley.newRequestQueue(
        context.applicationContext,
        HurlStack(null, PqcTlsSocketFactory.create())
    )

    companion object {
        private const val FILE_TIMEOUT_MS = 30_000

        @Volatile
        private var INSTANCE: ApiClient? = null

        fun getInstance(context: Context): ApiClient {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: ApiClient(context).also { INSTANCE = it }
            }
        }
    }

    fun <T> addToRequestQueue(request: Request<T>) {
        requestQueue.add(request)
    }

    // GET request
    fun get(url: String, listener: Response.Listener<String>, errorListener: Response.ErrorListener) {
        val stringRequest = StringRequest(Request.Method.GET, url, listener, errorListener)
        addToRequestQueue(stringRequest)
    }

    // Kotlinx.serialization support functions

    /**
     * POST request with kotlinx.serialization support
     * Serializes the request object to JSON and deserializes the response
     */
    suspend inline fun <reified T, reified R> postSerialized(
        url: String,
        requestData: T,
        headers: Map<String, String> = emptyMap()
    ): R = postSerialized(url, requestData, headers, Json)

    /**
     * POST request with kotlinx.serialization support using a custom JSON instance
     * Serializes the request object to JSON and deserializes the response
     */
    suspend inline fun <reified T, reified R> postSerialized(
        url: String,
        requestData: T,
        headers: Map<String, String> = emptyMap(),
        json: Json
    ): R = suspendCoroutine { continuation ->
        val request = object : Request<String>(Method.POST, url, Response.ErrorListener { error ->
            continuation.resumeWithException(error)
        }) {
            override fun getHeaders(): Map<String, String> {
                val requestHeaders = HashMap<String, String>()
                requestHeaders["Content-Type"] = "application/json"
                requestHeaders["Accept"] = "application/json"
                if (headers.isNotEmpty()) {
                    requestHeaders.putAll(headers)
                }
                return requestHeaders
            }

            override fun getBody(): ByteArray {
                return try {
                    val jsonString = json.encodeToString(requestData)
                    jsonString.toByteArray(Charsets.UTF_8)
                } catch (e: Exception) {
                    throw Exception("Failed to serialize request: ${e.message}")
                }
            }

            override fun parseNetworkResponse(response: NetworkResponse): Response<String> {
                return try {
                    val charset = HttpHeaderParser.parseCharset(response.headers, "utf-8")
                    val responseString = String(response.data, Charset.forName(charset))
                    Response.success(responseString, HttpHeaderParser.parseCacheHeaders(response))
                } catch (e: Exception) {
                    Response.error(ParseError(e))
                }
            }

            override fun deliverResponse(response: String) {
                try {
                    val deserializedResponse = json.decodeFromString<R>(response)
                    continuation.resume(deserializedResponse)
                } catch (e: Exception) {
                    continuation.resumeWithException(Exception("Failed to deserialize response: ${e.message}"))
                }
            }
        }
        
        addToRequestQueue(request)
    }

    /**
     * POST request with pre-serialized JSON string
     */
    suspend fun postJsonString(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap()
    ): String = suspendCoroutine { continuation ->
        val request = object : Request<String>(Method.POST, url, Response.ErrorListener { error ->
            continuation.resumeWithException(error)
        }) {
            override fun getHeaders(): Map<String, String> {
                val requestHeaders = HashMap<String, String>()
                requestHeaders["Content-Type"] = "application/json"
                requestHeaders["Accept"] = "application/json"
                if (headers.isNotEmpty()) {
                    requestHeaders.putAll(headers)
                }
                return requestHeaders
            }

            override fun getBody(): ByteArray {
                return jsonBody.toByteArray(Charsets.UTF_8)
            }

            override fun parseNetworkResponse(response: NetworkResponse): Response<String> {
                return try {
                    val charset = HttpHeaderParser.parseCharset(response.headers, "utf-8")
                    val responseString = String(response.data, Charset.forName(charset))
                    Response.success(responseString, HttpHeaderParser.parseCacheHeaders(response))
                } catch (e: Exception) {
                    Response.error(ParseError(e))
                }
            }

            override fun deliverResponse(response: String) {
                continuation.resume(response)
            }
        }

        addToRequestQueue(request)
    }

    /**
     * POST request with a multipart body, e.g. a file. Cancelling the calling coroutine cancels the request.
     */
    suspend fun postMultipart(
        url: String,
        body: MultipartBody,
        headers: Map<String, String> = emptyMap()
    ): Unit = suspendCancellableCoroutine { continuation ->
        val bytes = Buffer().also { body.writeTo(it) }.readByteArray()

        val request = object : Request<Unit>(Method.POST, url, Response.ErrorListener { error ->
            continuation.resumeWithException(error)
        }) {
            override fun getHeaders(): Map<String, String> = headers

            // includes the boundary
            override fun getBodyContentType(): String = body.contentType().toString()

            override fun getBody(): ByteArray = bytes

            override fun parseNetworkResponse(response: NetworkResponse): Response<Unit> =
                Response.success(Unit, null)

            override fun deliverResponse(response: Unit) {
                continuation.resume(Unit)
            }
        }
        // Volley's default of 2.5 s is short for a file on a slow connection
        request.retryPolicy = DefaultRetryPolicy(FILE_TIMEOUT_MS, 0, DefaultRetryPolicy.DEFAULT_BACKOFF_MULT)

        continuation.invokeOnCancellation { request.cancel() }
        addToRequestQueue(request)
    }

    /**
     * GET request with kotlinx.serialization support
     * Deserializes the JSON response to the specified type
     */
    suspend inline fun <reified T> getSerialized(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): T = getSerialized(url, headers, Json)

    /**
     * GET request with kotlinx.serialization support using a custom JSON instance
     * Deserializes the JSON response to the specified type
     *
     * Cancelling the calling coroutine cancels the Volley request, so a stopped worker does not
     * keep sending requests.
     */
    suspend inline fun <reified T> getSerialized(
        url: String,
        headers: Map<String, String> = emptyMap(),
        json: Json
    ): T = suspendCancellableCoroutine { continuation ->
        val request = object : Request<String>(Method.GET, url, Response.ErrorListener { error ->
            continuation.resumeWithException(error)
        }) {
            override fun getHeaders(): Map<String, String> {
                val requestHeaders = HashMap<String, String>()
                requestHeaders["Content-Type"] = "application/json"
                requestHeaders["Accept"] = "application/json"
                if (headers.isNotEmpty()) {
                    requestHeaders.putAll(headers)
                }
                return requestHeaders
            }

            override fun parseNetworkResponse(response: NetworkResponse): Response<String> {
                return try {
                    val charset = HttpHeaderParser.parseCharset(response.headers, "utf-8")
                    val responseString = String(response.data, Charset.forName(charset))
                    Response.success(responseString, HttpHeaderParser.parseCacheHeaders(response))
                } catch (e: Exception) {
                    Response.error(ParseError(e))
                }
            }

            override fun deliverResponse(response: String) {
                try {
                    val deserializedResponse = json.decodeFromString<T>(response)
                    continuation.resume(deserializedResponse)
                } catch (e: Exception) {
                    continuation.resumeWithException(Exception("Failed to deserialize response: ${e.message}"))
                }
            }
        }

        continuation.invokeOnCancellation { request.cancel() }
        addToRequestQueue(request)
    }

    /**
     * GET request with kotlinx.serialization support using endpoint and token
     * Automatically constructs the full URL from baseUrl + endpoint and adds Authorization header
     */
    suspend inline fun <reified T> getSerialized(
        endpoint: String,
        token: String
    ): T {
        val headers = mapOf("Authorization" to "Bearer $token")
        return getSerialized(endpoint, headers)
    }
}