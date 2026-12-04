
package com.nathan.chesscamera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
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
    private const val NUM_CHANNELS = 3
    private const val NUM_OUTPUT_CHANNELS = 17
    private const val PADDING_COLOR = 114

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

            require(inputTensor.shape().contentEquals(
                intArrayOf(1, 3, INPUT_SIZE, INPUT_SIZE)
            )) {
                "Unexpected input shape"
            }

            require(outputTensor.dataType() == DataType.FLOAT32) {
                "Expected FLOAT32 output, got ${outputTensor.dataType()}"
            }

            val inputBuffer = preprocessImage(testBitmap)

            val outputShape = outputTensor.shape()
            val outputElements = outputShape.fold(1) { total, dimension ->
                total * dimension
            }

            val outputBuffer = ByteBuffer
                .allocateDirect(outputElements * 4)
                .order(ByteOrder.nativeOrder())

            Log.d(TAG, "Starting inference...")

            val startTime = System.currentTimeMillis()

            interpreter.run(inputBuffer, outputBuffer)

            val elapsed = System.currentTimeMillis() - startTime
            Log.d(TAG, "Inference completed in $elapsed ms")

            outputBuffer.rewind()
            decodeOutput(outputBuffer, outputShape)

        } catch (e: Exception) {
            Log.e(TAG, "TFLite failed: ${e.message}", e)

        } finally {
            interpreter?.close()
        }
    }

    /**
     * Creates a 960x960 letterboxed image and writes it in NCHW order:
     * all R values, then all G values, then all B values.
     */
    private fun preprocessImage(bitmap: Bitmap): ByteBuffer {
        val letterboxed = letterbox(bitmap)

        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        letterboxed.getPixels(
            pixels,
            0,
            INPUT_SIZE,
            0,
            0,
            INPUT_SIZE,
            INPUT_SIZE
        )

        val planeSize = INPUT_SIZE * INPUT_SIZE
        val buffer = ByteBuffer
            .allocateDirect(NUM_CHANNELS * planeSize * 4)
            .order(ByteOrder.nativeOrder())

        // NCHW: R plane
        for (pixel in pixels) {
            buffer.putFloat(Color.red(pixel) / 255f)
        }

        // NCHW: G plane
        for (pixel in pixels) {
            buffer.putFloat(Color.green(pixel) / 255f)
        }

        // NCHW: B plane
        for (pixel in pixels) {
            buffer.putFloat(Color.blue(pixel) / 255f)
        }

        buffer.rewind()
        return buffer
    }

    private fun letterbox(bitmap: Bitmap): Bitmap {
        val originalWidth = bitmap.width
        val originalHeight = bitmap.height

        val scale = INPUT_SIZE.toFloat() /
            maxOf(originalWidth, originalHeight)

        val newWidth = (originalWidth * scale + 0.5f).toInt()
        val newHeight = (originalHeight * scale + 0.5f).toInt()

        val scaled = Bitmap.createScaledBitmap(
            bitmap, newWidth, newHeight, true
        )

        val paddingX = INPUT_SIZE - newWidth
        val paddingY = INPUT_SIZE - newHeight

        val left = kotlin.math.round(paddingX / 2f - 0.1f).toInt()
        val top = kotlin.math.round(paddingY / 2f - 0.1f).toInt()

        val result = Bitmap.createBitmap(
            INPUT_SIZE,
            INPUT_SIZE,
            Bitmap.Config.ARGB_8888
        )

        val canvas = Canvas(result)
        canvas.drawColor(Color.rgb(114, 114, 114))

        canvas.drawBitmap(scaled, left.toFloat(), top.toFloat(), null)

        Log.d(TAG, "Letterbox: ${originalWidth}x${originalHeight} -> ${newWidth}x${newHeight}, padding=($left,$top)")

        return result
    }

    /**
     * Decode model output [1, 17, 18900] to find corner keypoints.
     * Shape is channel-first: 17 channels, 18900 spatial positions.
     */
    private fun decodeOutput(buffer: ByteBuffer, shape: IntArray) {
        Log.d(TAG, "Decoding output...")

        if (shape.size != 3 ||
            shape[0] != 1 ||
            shape[1] != NUM_OUTPUT_CHANNELS
        ) {
            Log.e(TAG, "Unexpected output shape: ${shape.contentToString()}")
            return
        }

        val numChannels = shape[1]  // 17
        val numPredictions = shape[2]  // 18900

        val values = FloatArray(numChannels * numPredictions)
        for (i in 0 until values.size) {
            values[i] = buffer.float
        }

        fun value(channel: Int, prediction: Int): Float {
            return values[channel * numPredictions + prediction]
        }

        // Find best detection (highest class confidence in channel 4)
        var bestConfidence = Float.NEGATIVE_INFINITY
        var bestIndex = -1

        for (i in 0 until numPredictions) {
            val confidence = value(4, i)
            if (confidence > bestConfidence) {
                bestConfidence = confidence
                bestIndex = i
            }
        }

        Log.d(TAG, "Best detection: index=$bestIndex, confidence=$bestConfidence")

        if (bestIndex >= 0) {
            // Extract 4 keypoints from channels 5-16 (3 per keypoint: x, y, visibility)
            for (k in 0 until 4) {
                val baseChannel = 5 + k * 3

                val x = value(baseChannel, bestIndex)
                val y = value(baseChannel + 1, bestIndex)
                val visibility = value(baseChannel + 2, bestIndex)

                Log.d(TAG, "Corner $k: x=$x, y=$y, visibility=$visibility")
            }
        } else {
            Log.d(TAG, "No valid detection found (best confidence: $bestConfidence)")
        }
    }
}
