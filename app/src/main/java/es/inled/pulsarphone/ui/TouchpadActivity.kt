package es.inled.pulsarphone.ui

import android.os.Bundle
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import es.inled.pulsarphone.databinding.ActivityTouchpadBinding
import es.inled.pulsarphone.net.PulsarApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.abs

class TouchpadActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTouchpadBinding

    private var sensitivity = 1.5f
    private val prefs by lazy { getSharedPreferences("pulsar_touchpad_prefs", MODE_PRIVATE) }

    private var lastX = 0f
    private var lastY = 0f
    private var startX = 0f
    private var startY = 0f
    private var startTime = 0L
    private var isDragging = false
    private var pointerCount = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTouchpadBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationOnClickListener {
            finish()
        }

        setupSensitivitySlider()
        setupTouchSurface()
        setupButtons()
        setupKeyboard()
    }

    private fun setupSensitivitySlider() {
        sensitivity = prefs.getFloat("touchpad_sensitivity", 1.5f)
        binding.sliderSensitivity.value = sensitivity.coerceIn(0.5f, 3.5f)
        binding.tvSensitivityValue.text = String.format(java.util.Locale.US, "%.1fx", sensitivity)

        binding.sliderSensitivity.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                sensitivity = value
                binding.tvSensitivityValue.text = String.format(java.util.Locale.US, "%.1fx", value)
                prefs.edit().putFloat("touchpad_sensitivity", value).apply()
            }
        }
    }

    private fun setupTouchSurface() {
        binding.touchSurface.setOnTouchListener { _, event ->
            pointerCount = event.pointerCount

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    startX = event.x
                    startY = event.y
                    startTime = System.currentTimeMillis()
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    lastY = event.getY(0)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount == 1) {
                        val dx = (event.x - lastX) * sensitivity
                        val dy = (event.y - lastY) * sensitivity

                        if (abs(event.x - startX) > 8 || abs(event.y - startY) > 8) {
                            isDragging = true
                        }

                        if (abs(dx) > 0.5f || abs(dy) > 0.5f) {
                            lifecycleScope.launch(Dispatchers.IO) {
                                PulsarApiClient.sendMouseMove(dx, dy)
                            }
                        }

                        lastX = event.x
                        lastY = event.y
                    } else if (event.pointerCount == 2) {
                        // Two finger scroll
                        val currentY = (event.getY(0) + event.getY(1)) / 2f
                        val dy = (currentY - lastY) * 0.15f
                        if (abs(dy) > 0.5f) {
                            lifecycleScope.launch(Dispatchers.IO) {
                                PulsarApiClient.sendMouseScroll(if (dy > 0) 1f else -1f)
                            }
                        }
                        lastY = currentY
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val duration = System.currentTimeMillis() - startTime
                    val dist = abs(event.x - startX) + abs(event.y - startY)

                    if (!isDragging && duration < 300 && dist < 15) {
                        // 1 Finger Tap -> Left Click
                        lifecycleScope.launch(Dispatchers.IO) {
                            PulsarApiClient.sendMouseClick("left")
                        }
                    }
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (pointerCount == 2) {
                        val duration = System.currentTimeMillis() - startTime
                        if (duration < 350) {
                            // 2 Finger Tap -> Right Click
                            lifecycleScope.launch(Dispatchers.IO) {
                                PulsarApiClient.sendMouseClick("right")
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun setupButtons() {
        binding.btnLeftClick.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                PulsarApiClient.sendMouseClick("left")
            }
        }

        binding.btnRightClick.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                PulsarApiClient.sendMouseClick("right")
            }
        }

        binding.btnKeyEsc.setOnClickListener { sendKey("Escape") }
        binding.btnKeyTab.setOnClickListener { sendKey("Tab") }
        binding.btnKeySpace.setOnClickListener { sendKey("space") }
        binding.btnKeyEnter.setOnClickListener { sendKey("Return") }
        binding.btnKeyBackspace.setOnClickListener { sendKey("BackSpace") }
    }

    private fun setupKeyboard() {
        binding.btnSendText.setOnClickListener {
            sendTypedText()
        }

        binding.etKeyboardInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTypedText()
                true
            } else {
                false
            }
        }
    }

    private fun sendTypedText() {
        val text = binding.etKeyboardInput.text?.toString().orEmpty()
        if (text.isNotEmpty()) {
            lifecycleScope.launch(Dispatchers.IO) {
                PulsarApiClient.sendKeyboardText(text)
            }
            binding.etKeyboardInput.setText("")
        }
    }

    private fun sendKey(key: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            PulsarApiClient.sendKeyboardKey(key)
        }
    }
}
