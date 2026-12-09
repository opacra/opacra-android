// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer

/** Camera2 frames stay in RAM; ZXing core decodes locally. No image file is written. */
internal class QrScanner(private val activity: Activity, private val found: (String) -> Unit) {
    private val mainHandler=Handler(activity.mainLooper)
    private var closed=false // Owner state and camera/session callbacks run on the main looper.
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var report: (String) -> Unit = {}
    private var preview: TextureView? = null
    private var previewSurface: Surface? = null
    private var panel: LinearLayout? = null
    @Volatile internal var framesProcessed=0
        private set
    @Volatile private var finished=false
    fun open(container: LinearLayout, failure: (String) -> Unit) {
        report=failure
        panel=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
        panel!!.addView(TextView(activity).apply {text="Point the camera at an Opacra QR code. Camera frames are not saved.";setTextColor(android.graphics.Color.WHITE)})
        preview=TextureView(activity).apply {
            surfaceTextureListener=object:TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(t:SurfaceTexture,w:Int,h:Int){start()}
                override fun onSurfaceTextureSizeChanged(t:SurfaceTexture,w:Int,h:Int){}
                override fun onSurfaceTextureUpdated(t:SurfaceTexture){}
                override fun onSurfaceTextureDestroyed(t:SurfaceTexture):Boolean {close();return true}
            }
        }
        panel!!.addView(preview,LinearLayout.LayoutParams(-1,(240*activity.resources.displayMetrics.density).toInt()))
        panel!!.addView(Button(activity).apply {text="Close camera";setOnClickListener {close()}})
        container.addView(panel,2)
        preview!!.post {preview?.requestRectangleOnScreen(android.graphics.Rect(0,0,preview!!.width,preview!!.height),true)}
        if(activity.checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)
            activity.requestPermissions(arrayOf(Manifest.permission.CAMERA),73)
        else start()
    }
    fun permissionResult(request: Int, results: IntArray) {
        if(closed) return
        if(request==73)if(results.firstOrNull()==PackageManager.PERMISSION_GRANTED)start() else report("Camera permission was not granted.")
    }
    private fun start() {
        if(finished || thread!=null || preview?.isAvailable!=true || activity.checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)return
        try {
            val manager=activity.getSystemService(CameraManager::class.java)
            val id=manager.cameraIdList.firstOrNull {manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_BACK} ?: manager.cameraIdList.first()
            val sizes=manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(ImageFormat.YUV_420_888)
            val size=sizes.filter {it.width<=1280 && it.height<=960}.maxByOrNull {it.width*it.height} ?: sizes.minBy {it.width*it.height}
            val texture=preview!!.surfaceTexture!!
            texture.setDefaultBufferSize(size.width,size.height)
            previewSurface=Surface(texture)
            thread=CrashGuard.handlerThread("local-qr").apply {start()}
            val handler=Handler(thread!!.looper)
            reader=ImageReader.newInstance(size.width,size.height,ImageFormat.YUV_420_888,2)
            reader!!.setOnImageAvailableListener({ r ->
                val image=try {r.acquireLatestImage()}catch(_:IllegalStateException){null} ?: return@setOnImageAvailableListener
                try {
                    if(!finished) {
                        framesProcessed++
                        val plane=image.planes[0];val buffer=plane.buffer;val width=image.width;val height=image.height
                        val bytes=ByteArray(width*height)
                        for(y in 0 until height)for(x in 0 until width)bytes[y*width+x]=buffer.get(y*plane.rowStride+x*plane.pixelStride)
                        val source=PlanarYUVLuminanceSource(bytes,width,height,0,0,width,height,false)
                        val decoder=MultiFormatReader().apply {setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))}
                        try {val result=decoder.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
                            finished=true;activity.runOnUiThread {if(!closed) found(result)}
                        }catch(_: NotFoundException){} finally {decoder.reset();bytes.fill(0)}
                    }
                }finally{image.close()}
            },handler)
            manager.openCamera(id,object: CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if(finished){device.close();return};camera=device
                    val scanSurface=reader?.surface ?: run {device.close();return}
                    val visibleSurface=previewSurface ?: run {device.close();return}
                    try {device.createCaptureSession(listOf(scanSurface,visibleSurface),object: CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if(finished){s.close();return};session=s
                            try {
                                val request=device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {addTarget(scanSurface);addTarget(visibleSurface);set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)}
                                s.setRepeatingRequest(request.build(),null,handler)
                            } catch (_:Exception) {cameraFailure("Camera could not start.")}
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession){s.close();cameraFailure("Camera could not start.")}
                    },mainHandler)} catch (_:Exception) {cameraFailure("Camera could not start.")}
                }
                override fun onDisconnected(device: CameraDevice){device.close();cameraFailure("Camera disconnected.")}
                override fun onError(device: CameraDevice,error: Int){device.close();cameraFailure("Camera could not start.")}
            },mainHandler)
        }catch(_: Exception){cameraFailure("Camera unavailable. Paste the address instead.")}
    }
    private fun cameraFailure(message:String) {
        if(closed) return
        val notify=report
        close()
        notify(message)
    }
    fun close() {
        if(closed) return
        closed=true;report={}
        finished=true
        val s=session;session=null;val c=camera;camera=null;val r=reader;reader=null
        val surface=previewSurface;previewSurface=null;val t=thread;thread=null
        // Serialize teardown behind frame callbacks so an Image is not closed while decoding.
        val release=Runnable {s?.close();c?.close();r?.close();surface?.release();t?.quitSafely()}
        if(t!=null)Handler(t.looper).post(release) else release.run()
        activity.runOnUiThread {preview?.surfaceTextureListener=null;preview=null;panel?.let {(it.parent as? android.view.ViewGroup)?.removeView(it)};panel=null}
    }
}
