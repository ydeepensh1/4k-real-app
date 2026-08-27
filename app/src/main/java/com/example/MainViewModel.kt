package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class PageItem(
    val index: Int,
    val originalBitmap: Bitmap,
    val isSelected: Boolean = true,
    val status: RenderStatus = RenderStatus.IDLE,
    val renderedBitmap: Bitmap? = null,
    val isShowingOriginal: Boolean = true // for before/after toggle
)

enum class RenderStatus {
    IDLE, LOADING, SUCCESS, ERROR
}

class MainViewModel : ViewModel() {
    private val _pages = MutableStateFlow<List<PageItem>>(emptyList())
    val pages: StateFlow<List<PageItem>> = _pages.asStateFlow()

    private val _isProcessingPdf = MutableStateFlow(false)
    val isProcessingPdf = _isProcessingPdf.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating = _isGenerating.asStateFlow()

    private val _progress = MutableStateFlow(0 to 0) // (completed, total)
    val progress = _progress.asStateFlow()
    
    private val _isZipping = MutableStateFlow(false)
    val isZipping = _isZipping.asStateFlow()
    
    private val _zipUri = MutableStateFlow<Uri?>(null)
    val zipUri = _zipUri.asStateFlow()

    fun loadPdf(context: Context, uri: Uri) {
        viewModelScope.launch {
            _isProcessingPdf.value = true
            _pages.value = emptyList()
            _zipUri.value = null
            
            val bitmaps = PdfRendererManager.renderPdfPagesToBitmaps(context, uri)
            _pages.value = bitmaps.mapIndexed { index, bitmap ->
                PageItem(index = index, originalBitmap = bitmap)
            }
            
            _isProcessingPdf.value = false
        }
    }

    fun togglePageSelection(index: Int) {
        _pages.update { currentPages ->
            currentPages.map {
                if (it.index == index) it.copy(isSelected = !it.isSelected) else it
            }
        }
    }
    
    fun toggleBeforeAfter(index: Int) {
        _pages.update { currentPages ->
            currentPages.map {
                if (it.index == index && it.renderedBitmap != null) {
                    it.copy(isShowingOriginal = !it.isShowingOriginal)
                } else it
            }
        }
    }

    fun generateRenders() {
        if (_isGenerating.value) return
        viewModelScope.launch {
            _isGenerating.value = true
            _zipUri.value = null
            
            val selectedPages = _pages.value.filter { it.isSelected }
            _progress.value = 0 to selectedPages.size
            
            // Mark selected as loading
            _pages.update { currentPages ->
                currentPages.map {
                    if (it.isSelected) it.copy(status = RenderStatus.LOADING, renderedBitmap = null, isShowingOriginal = true)
                    else it
                }
            }
            
            val semaphore = Semaphore(4) // Concurrency cap 4
            
            val jobs = selectedPages.map { page ->
                async {
                    semaphore.withPermit {
                        generateSingleRender(page.index, page.originalBitmap)
                    }
                }
            }
            
            jobs.awaitAll()
            
            _isGenerating.value = false
        }
    }

    fun regeneratePage(index: Int) {
        viewModelScope.launch {
            val page = _pages.value.find { it.index == index } ?: return@launch
            
            _pages.update { currentPages ->
                currentPages.map {
                    if (it.index == index) it.copy(status = RenderStatus.LOADING, renderedBitmap = null, isShowingOriginal = true)
                    else it
                }
            }
            
            generateSingleRender(index, page.originalBitmap)
        }
    }

    private suspend fun generateSingleRender(index: Int, bitmap: Bitmap) {
        val result = generateImageWithGemini(bitmap)
        
        withContext(Dispatchers.Main) {
            if (result != null) {
                _pages.update { currentPages ->
                    currentPages.map {
                        if (it.index == index) it.copy(status = RenderStatus.SUCCESS, renderedBitmap = result, isShowingOriginal = false)
                        else it
                    }
                }
            } else {
                _pages.update { currentPages ->
                    currentPages.map {
                        if (it.index == index) it.copy(status = RenderStatus.ERROR)
                        else it
                    }
                }
            }
            
            // Update progress if we are in batch mode
            if (_isGenerating.value) {
                _progress.update { (completed, total) -> (completed + 1) to total }
            }
        }
    }

    private suspend fun generateImageWithGemini(bitmap: Bitmap): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val base64Image = bitmap.toBase64()
            val apiKey = BuildConfig.GEMINI_API_KEY
            if (apiKey.isEmpty() || apiKey == "MY_GEMINI_API_KEY") {
                return@withContext null // Need valid key
            }

            val prompt = "Transform this flat UI/design mockup into a photorealistic, editorial-quality photograph of the real physical scene or product it depicts. Maintain exact layout, text content, color palette, and composition from the source. Render as if shot on a full-frame camera, 50mm lens, natural directional lighting, realistic material textures (skin, fabric, metal, glass as applicable), accurate shadows and reflections, shallow depth of field where appropriate. Output at 4K resolution (3840x2160), hyper-detailed, no text distortion, no extra limbs or artifacts, no watermarks, no stock-photo look - should read as an authentic on-location photograph, not a render or illustration."
            
            val request = GenerateContentRequest(
                contents = listOf(Content(
                    parts = listOf(
                        Part(text = prompt),
                        Part(inlineData = InlineData(mimeType = "image/jpeg", data = base64Image))
                    )
                )),
                generationConfig = GenerationConfig(
                    imageConfig = ImageConfig(aspectRatio = "16:9", imageSize = "4K"),
                    responseModalities = listOf("TEXT", "IMAGE")
                )
            )
            
            val response = RetrofitClient.service.generateContent(apiKey, request)
            
            // Find image response
            val base64Output = response.candidates?.firstOrNull()?.content?.parts?.find { it.inlineData != null }?.inlineData?.data
                ?: return@withContext null
                
            val bytes = Base64.decode(base64Output, Base64.DEFAULT)
            return@withContext BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            e.printStackTrace()
            return@withContext null
        }
    }

    fun downloadAll(context: Context) {
        viewModelScope.launch {
            _isZipping.value = true
            
            val successPages = _pages.value.filter { it.status == RenderStatus.SUCCESS && it.renderedBitmap != null }
            if (successPages.isEmpty()) {
                _isZipping.value = false
                return@launch
            }
            
            val zipFile = withContext(Dispatchers.IO) {
                try {
                    val file = File(context.cacheDir, "renders.zip")
                    val fileOut = FileOutputStream(file)
                    val zipOut = ZipOutputStream(fileOut)
                    
                    for (page in successPages) {
                        val entry = ZipEntry("page-${String.format("%02d", page.index + 1)}.png")
                        zipOut.putNextEntry(entry)
                        
                        val bos = ByteArrayOutputStream()
                        page.renderedBitmap!!.compress(Bitmap.CompressFormat.PNG, 100, bos)
                        val bytes = bos.toByteArray()
                        
                        zipOut.write(bytes)
                        zipOut.closeEntry()
                    }
                    
                    zipOut.close()
                    fileOut.close()
                    file
                } catch (e: Exception) {
                    e.printStackTrace()
                    null
                }
            }
            
            if (zipFile != null) {
                // Return cache URI to UI (UI can use FileProvider to save it or share it)
                _zipUri.value = Uri.fromFile(zipFile)
            }
            
            _isZipping.value = false
        }
    }

    private fun Bitmap.toBase64(): String {
        val outputStream = ByteArrayOutputStream()
        compress(Bitmap.CompressFormat.JPEG, 80, outputStream)
        return Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP)
    }
}
