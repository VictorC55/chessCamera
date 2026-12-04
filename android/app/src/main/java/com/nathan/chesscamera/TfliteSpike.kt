
package com.nathan.chesscamera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder

object TfliteSpike {

    private const val TAG = "TFLITE_SPIKE"
    private const val MODEL_FILE = "last_recal.tflite"
    private const val INPUT_SIZE = 960
    private const val PADDING_COLOR = 114f  // Gray color used by YOLO for letterboxing

    fun runTest(context: Context, testBitmap: Bitmap) {
        var interpreter: Interpreter? = null

        try {
            Log.d(TAG, "Loading model...")

            val modelBuffer = FileUtil.loadMappedFile(context, MODEL_FILE)
            interpreter = Interpreter(modelBuffer)

            // 1. Inspect model input and output specifications
            val inputTensor = interpreter.getInputTensor(0)
            val outputTensor = interpreter.getOutputTensor(0)

            Log.d(TAG, "Input shape: ${inputTensor.shape().contentToString()}")
            Log.d(TAG, "Input type: ${inputTensor.dataType()}")
            Log.d(TAG, "Output shape: ${outputTensor.shape().contentToString()}")
            Log.d(TAG, "Output type: ${outputTensor.dataType()}")

            // 2. Preprocess image with letterboxing (matches Python's LetterBox)
            val inputBuffer = preprocessImage(testBitmap)

            // 3. Allocate output buffer [1, 17, 18900]
            val outputShape = outputTensor.shape()
            val outputType = outputTensor.dataType()

            val bytesPerElement = when (outputType) {
                DataType.FLOAT32, DataType.INT32 -> 4
                DataType.UINT8, DataType.INT8, DataType.BOOL -> 1
                else -> throw IllegalArgumentException(
                    "Unsupported output data type: $outputType"
                )
            }

            var outputElements = 1
            for (dimension in outputShape) {
                outputElements *= dimension
            }

            val outputBuffer = ByteBuffer
                .allocateDirect(outputElements * bytesPerElement)
                .order(ByteOrder.nativeOrder())

            // 4. Run inference
            Log.d(TAG, "Starting inference...")

            val startTime = System.currentTimeMillis()

            interpreter.run(inputBuffer, outputBuffer)

            val endTime = System.currentTimeMillis()

            Log.d(
                TAG,
                "Inference completed in ${endTime - startTime} ms!"
            )

            // 5. Decode output to find corners
            outputBuffer.rewind()
            decodeOutput(outputBuffer, outputShape, outputType)

        } catch (e: Exception) {
            Log.e(TAG, "TFLite failed: ${e.message}", e)

        } finally {
            interpreter?.close()
        }
    }

    /**
     * Preprocess image to match Python's LetterBox preprocessing:
     * 1. Letterbox the image to 960x960 with gray padding
     * 2. Convert to RGB (Python uses cv2 which is BGR, then ::-1 to flip to RGB)
     * 3. Normalize to 0-1
     * 4. Convert to NCHW format [1, 3, 960, 960]
     */
    private fun preprocessImage(bitmap: Bitmap): ByteBuffer {
        val letterboxed = letterbox(bitmap, INPUT_SIZE, PADDING_COLOR)
        
        // Convert to RGB and normalize
        val rgb = Bitmap.createBitmap(letterboxed.width, letterboxed.height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(rgb)
        canvas.drawBitmap(letterboxed, 0f, 0f, null)
        
        val pixels = IntArray(letterboxed.width * letterboxed.height)
        rgb.getPixels(pixels)
        
        // Create input buffer: [1, 3, 960, 960] floats
        val bufferSize = 1 * 3 * INPUT_SIZE * INPUT_SIZE * 4
        val buffer = ByteBuffer.allocateDirect(bufferSize).order(ByteOrder.nativeOrder())
        
        for (y in 0 until INPUT_SIZE) {
            for (x in 0 until INPUT_SIZE) {
                val pixel = pixels[y * INPUT_SIZE + x]
                val r = Color.red(pixel) / 255f
                val g = Color.green(pixel) / 255f
                val b = Color.blue(pixel) / 255f
                
                // NCHW format: channel, height, width
                buffer.putFloat(r)
                buffer.putFloat(g)
                buffer.putFloat(b)
            }
        }
        
        buffer.rewind()
        return buffer
    }

    /**
     * Letterbox the image to target size with padding.
     * Matches ultralytics.data.augment.LetterBox behavior.
     */
    private fun letterbox(bitmap: Bitmap, targetSize: Int, paddingColor: Float): Bitmap {
        val originalWidth = bitmap.width
        val originalHeight = bitmap.height
        val scale = targetSize.toFloat() / maxOf(originalWidth, originalHeight)
        
        val newWidth = (originalWidth * scale).toInt()
        val newHeight = (originalHeight * scale).toInt()
        
        // Resize
        val scaled = Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
        
        // Create letterboxed image with padding
        val letterboxed = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(letterboxed)
        
        // Fill with padding color (gray)
        val padColor = Color.rgb(paddingColor.toInt(), paddingColor.toInt(), paddingColor.toInt())
        canvas.drawColor(padColor)
        
        // Draw scaled image centered
        val xOffset = (targetSize - newWidth) / 2f
        val yOffset = (targetSize - newHeight) / 2f
        canvas.drawBitmap(scaled, xOffset, yOffset, null)
        
        return letterboxed
    }

    /**
     * Decode model output [1, 17, 18900] to find corner keypoints.
     * YOLO pose format: 17 values per prediction (4 keypoints + 13 confidence/objectness)
     */
    private fun decodeOutput(buffer: ByteBuffer, shape: IntArray, dataType: DataType) {
        Log.d(TAG, "Decoding output...")
        
        // Shape should be [1, 17, 18900]
        if (shape.size != 3 || shape[0] != 1 || shape[1] != 17) {
            Log.e(TAG, "Unexpected output shape: ${shape.contentToString()}")
            return
        }
        
        val numPredictions = shape[2]  // 18900
        val keypointsPerPrediction = shape[1]  // 17
        
        // Read all predictions
        val predictions = mutableListOf<FloatArray>()
        
        for (i in 0 until numPredictions) {
            val pred = FloatArray(keypointsPerPrediction)
            for (j in 0 until keypointsPerPrediction) {
                pred[j] = when (dataType) {
                    DataType.FLOAT32 -> buffer.float
                    DataType.UINT8 -> buffer.get().toFloat() / 255f
                    DataType.INT8 -> buffer.get().toFloat() / 127f
                    else -> 0f
                }
            }
            predictions.add(pred)
        }
        
        // Find best detection (highest confidence)
        var bestConfidence = 0f
        var bestKeypoints: FloatArray? = null
        
        for (pred in predictions) {
            // For YOLO pose, confidence is typically in index 4 or 5
            val confidence = pred[4]  // Objectness/confidence score
            if (confidence > bestConfidence) {
                bestConfidence = confidence
                bestKeypoints = pred
            }
        }
        
        if (bestKeypoints != null && bestConfidence > 0.3f) {
            Log.d(TAG, "Best detection confidence: $bestConfidence")
            // Keypoints format: [x0, y0, x1, y1, x2, y2, x3, y3, ...confidences...]
            val x0 = bestKeypoints[0] * INPUT_SIZE
            val y0 = bestKeypoints[1] * INPUT_SIZE
            val x1 = bestKeypoints[3] * INPUT_SIZE
            val y1 = bestKeypoints[4] * INPUT_SIZE
            val x2 = bestKeypoints[6] * INPUT_SIZE
            val y2 = bestKeypoints[7] * INPUT_SIZE
            val x3 = bestKeypoints[9] * INPUT_SIZE
            val y3 = bestKeypoints[10] * INPUT_SIZE
            
            Log.d(TAG, "Corners: [($x0, $y0), ($x1, $y1), ($x2, $y2), ($x3, $y3)]")
        } else {
            Log.d(TAG, "No valid detection found (best confidence: $bestConfidence)")
        }
    }
}
