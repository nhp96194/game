package com.example

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.roundToInt

// Global dimension coordinates
const val ROWS = 7
const val COLS = 6

// ==========================================
// 1. DATA MODELS & ENUMS
// ==========================================

enum class TileType {
    NORMAL,
    FIRE,       // 3x3 Explosion radius
    LIGHTNING   // Clears full Row & Column
}

data class Tile(
    val id: String = java.util.UUID.randomUUID().toString(),
    val letter: Char,
    val type: TileType = TileType.NORMAL,
    val multiplier: Int = 1 // Optional score multiplier
)

// ==========================================
// 2. RETRO SYNTH AUDIO MANAGER
// ==========================================

object SoundEffects {
    var isMuted = false

    private fun playTone(freq: Double, durationMs: Int, type: String = "sine") {
        if (isMuted) return
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val sampleRate = 8000
                val numSamples = (durationMs * sampleRate / 1000)
                val sample = DoubleArray(numSamples)
                val generatedSnd = ByteArray(2 * numSamples)

                for (i in 0 until numSamples) {
                    val t = i.toDouble() / sampleRate
                    sample[i] = when (type) {
                        "sine" -> Math.sin(2.0 * Math.PI * freq * t)
                        "square" -> if (Math.sin(2.0 * Math.PI * freq * t) >= 0.0) 0.8 else -0.8
                        "noise" -> Math.random() * 1.6 - 0.8
                        else -> Math.sin(2.0 * Math.PI * freq * t)
                    }
                }

                var idx = 0
                for (dVal in sample) {
                    val valInt = (dVal * 32767).toInt().toShort()
                    generatedSnd[idx++] = (valInt.toInt() and 0x00ff).toByte()
                    generatedSnd[idx++] = ((valInt.toInt() and 0xff00) ushr 8).toByte()
                }

                val audioTrack = AudioTrack(
                    AudioManager.STREAM_MUSIC,
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    generatedSnd.size,
                    AudioTrack.MODE_STATIC
                )
                audioTrack.write(generatedSnd, 0, generatedSnd.size)
                audioTrack.play()
                delay(durationMs.toLong() + 30)
                audioTrack.release()
            } catch (e: Exception) {
                // Squelch background audio exceptions
            }
        }
    }

    fun playTick() {
        playTone(600.0, 30, "sine")
    }

    fun playWordSuccess() {
        playTone(493.88, 70, "sine") // B4
        playTone(587.33, 70, "sine") // D5
        playTone(740.0, 150, "sine") // F#5
    }

    fun playExplosion() {
        playTone(90.0, 350, "noise")
    }

    fun playError() {
        playTone(170.0, 200, "square")
    }
}

// ==========================================
// 3. GAME VIEWMODEL & MECHANICS
// ==========================================

class SwipeAndSpellViewModel(context: Context) : ViewModel() {
    private val sharedPrefs = context.getSharedPreferences("swipe_spell_prefs", Context.MODE_PRIVATE)

    companion object {
        // English standard scrabble layout weights
        val LetterWeights = mapOf(
            'A' to 8.2, 'B' to 1.5, 'C' to 2.8, 'D' to 4.3, 'E' to 12.7,
            'F' to 2.2, 'G' to 2.0, 'H' to 6.1, 'I' to 7.0, 'J' to 0.1,
            'K' to 0.8, 'L' to 4.0, 'M' to 2.4, 'N' to 6.8, 'O' to 7.5,
            'P' to 1.9, 'Q' to 0.1, 'R' to 6.0, 'S' to 6.3, 'T' to 9.1,
            'U' to 2.8, 'V' to 1.0, 'W' to 2.4, 'X' to 0.1, 'Y' to 2.0,
            'Z' to 0.1
        )
    }

    private val _gridState = MutableStateFlow<List<List<Tile>>>(emptyList())
    val gridState: StateFlow<List<List<Tile>>> = _gridState.asStateFlow()

    private val _selectedPath = MutableStateFlow<List<Pair<Int, Int>>>(emptyList())
    val selectedPath: StateFlow<List<Pair<Int, Int>>> = _selectedPath.asStateFlow()

    private val _currentTouchPos = MutableStateFlow<Offset?>(null)
    val currentTouchPos: StateFlow<Offset?> = _currentTouchPos.asStateFlow()

    private val _score = MutableStateFlow(0)
    val score: StateFlow<Int> = _score.asStateFlow()

    private val _highScore = MutableStateFlow(0)
    val highScore: StateFlow<Int> = _highScore.asStateFlow()

    private val _wordsSpelledCount = MutableStateFlow(0)
    val wordsSpelledCount: StateFlow<Int> = _wordsSpelledCount.asStateFlow()

    private val _hintPath = MutableStateFlow<List<Pair<Int, Int>>>(emptyList())
    val hintPath: StateFlow<List<Pair<Int, Int>>> = _hintPath.asStateFlow()

    // Screen shake trigger values
    private val _shakeOffset = MutableStateFlow(0f)
    val shakeOffset: StateFlow<Float> = _shakeOffset.asStateFlow()

    init {
        _highScore.value = sharedPrefs.getInt("high_score", 0)
        resetBoard()
    }

    private fun generateRandomLetter(): Char {
        val r = Math.random() * 100.0
        var sum = 0.0
        for ((char, weight) in LetterWeights) {
            sum += weight
            if (r <= sum) return char
        }
        return 'E'
    }

    fun resetBoard() {
        val nextGrid = List(ROWS) {
            List(COLS) {
                // 15% chance to have a score multiplier
                val isMult = Math.random() < 0.15
                val multValue = if (isMult) (2..3).random() else 1
                Tile(
                    letter = generateRandomLetter(),
                    type = TileType.NORMAL,
                    multiplier = multValue
                )
            }
        }
        _gridState.value = nextGrid
        _selectedPath.value = emptyList()
        _currentTouchPos.value = null
        _hintPath.value = emptyList()
    }

    fun clearStats() {
        _score.value = 0
        _wordsSpelledCount.value = 0
        resetBoard()
    }

    // Coordinates mapping and path drag state changes
    fun handleDragStart(row: Int, col: Int) {
        if (row in 0 until ROWS && col in 0 until COLS) {
            _selectedPath.value = listOf(Pair(row, col))
            SoundEffects.playTick()
        }
    }

    fun handleDragMove(row: Int, col: Int) {
        val current = _selectedPath.value
        if (current.isEmpty()) return

        if (row in 0 until ROWS && col in 0 until COLS) {
            val last = current.last()
            // Check adjacency (horizontal, vertical, diagonal)
            if (abs(last.first - row) <= 1 && abs(last.second - col) <= 1) {
                val indexInPath = current.indexOf(Pair(row, col))
                if (indexInPath == -1) {
                    // Safe to append
                    _selectedPath.value = current + Pair(row, col)
                    SoundEffects.playTick()
                } else if (indexInPath == current.size - 2) {
                    // Auto-retreat "undo" when back-dragging to second-to-last tile
                    _selectedPath.value = current.dropLast(1)
                    SoundEffects.playTick()
                }
            }
        }
    }

    fun updateTouchPos(offset: Offset?) {
        _currentTouchPos.value = offset
    }

    fun handleDragRelease() {
        val path = _selectedPath.value
        if (path.isEmpty()) return

        val word = getPathWordString().uppercase()
        if (word.length >= 3 && WordDictionary.isValidWord(word)) {
            // SUCCESSFUL SPELL!
            SoundEffects.playWordSuccess()
            _wordsSpelledCount.value += 1

            // Chain explosions calculation
            val toDestroy = mutableSetOf<Pair<Int, Int>>()
            toDestroy.addAll(path)

            var chainsFound = true
            while (chainsFound) {
                chainsFound = false
                val snapshot = toDestroy.toList()
                for (coord in snapshot) {
                    val tile = _gridState.value.getOrNull(coord.first)?.getOrNull(coord.second) ?: continue
                    if (tile.type == TileType.FIRE) {
                        // Explode a 3x3 surrounding radius
                        for (dr in -1..1) {
                            for (dc in -1..1) {
                                val nr = coord.first + dr
                                val nc = coord.second + dc
                                if (nr in 0 until ROWS && nc in 0 until COLS) {
                                    if (toDestroy.add(Pair(nr, nc))) {
                                        chainsFound = true
                                    }
                                }
                            }
                        }
                    } else if (tile.type == TileType.LIGHTNING) {
                        // Clear full Column and Row
                        for (c in 0 until COLS) {
                            if (toDestroy.add(Pair(coord.first, c))) {
                                chainsFound = true
                            }
                        }
                        for (r in 0 until ROWS) {
                            if (toDestroy.add(Pair(r, coord.second))) {
                                chainsFound = true
                            }
                        }
                    }
                }
            }

            // Calculate points: length based + multiplier elements + explosion bonus (5/each)
            var multiplierSum = 1
            for (coord in path) {
                val tile = _gridState.value.getOrNull(coord.first)?.getOrNull(coord.second)
                if (tile != null) {
                    multiplierSum += (tile.multiplier - 1)
                }
            }

            val baseScore = path.size * 15
            val explosionBonus = (toDestroy.size - path.size) * 5
            val totalEarned = (baseScore * multiplierSum) + explosionBonus

            _score.value += totalEarned
            if (_score.value > _highScore.value) {
                _highScore.value = _score.value
                sharedPrefs.edit().putInt("high_score", _score.value).apply()
            }

            // Power-up spawning rules
            var powerupType: TileType? = null
            var powerupCoord: Pair<Int, Int>? = null
            if (path.size == 5) {
                powerupType = TileType.FIRE
                powerupCoord = path.last()
            } else if (path.size >= 6) {
                powerupType = TileType.LIGHTNING
                powerupCoord = path.last()
            }

            // Trigger screen shake & retro explosion noise if power-up exploded
            val includesPowerupExplosion = toDestroy.any { coord ->
                val tile = _gridState.value.getOrNull(coord.first)?.getOrNull(coord.second)
                tile?.type != TileType.NORMAL && !path.contains(coord)
            }
            if (includesPowerupExplosion || toDestroy.size > path.size) {
                triggerScreenShake()
                SoundEffects.playExplosion()
            }

            // Apply gravity and grid rebuild
            val updatedGrid = _gridState.value.map { it.toMutableList() }

            // Step 1: Blank out exploded locations
            for (coord in toDestroy) {
                updatedGrid[coord.first][coord.second] = Tile(letter = ' ', type = TileType.NORMAL) // blank placeholder
            }

            // Step 2: Spawn powerup at requested coord if still in list
            if (powerupType != null && powerupCoord != null) {
                val (pr, pc) = powerupCoord
                if (pr in 0 until ROWS && pc in 0 until COLS) {
                    updatedGrid[pr][pc] = Tile(
                        letter = generateRandomLetter(),
                        type = powerupType
                    )
                }
            }

            // Step 3: For each column, shift letters downwards to refill
            for (col in 0 until COLS) {
                val nonExplodedTiles = mutableListOf<Tile>()
                for (row in (ROWS - 1) downTo 0) {
                    val tile = updatedGrid[row][col]
                    if (tile.letter != ' ') {
                        nonExplodedTiles.add(tile)
                    }
                }

                // Top up missing elements
                while (nonExplodedTiles.size < ROWS) {
                    // 12% probability to spawn random multi-score tiles in drops
                    val isMult = Math.random() < 0.12
                    val multVal = if (isMult) (2..3).random() else 1
                    nonExplodedTiles.add(
                        Tile(
                            letter = generateRandomLetter(),
                            type = TileType.NORMAL,
                            multiplier = multVal
                        )
                    )
                }

                // Place back into matrix from bottom up
                for (row in 0 until ROWS) {
                    val reversedIdx = (ROWS - 1) - row
                    updatedGrid[row][col] = nonExplodedTiles[reversedIdx]
                }
            }

            _gridState.value = updatedGrid.map { it.toList() }
        } else {
            // Invalid swipe path
            if (word.length >= 3) {
                SoundEffects.playError()
            }
        }

        // Reset inputs
        _selectedPath.value = emptyList()
        _currentTouchPos.value = null
        _hintPath.value = emptyList() // Clear any existing hints
    }

    private fun triggerScreenShake() {
        CoroutineScope(Dispatchers.Default).launch {
            val shakeStrength = listOf(14f, -12f, 9f, -8f, 5f, -3f, 0f)
            for (offset in shakeStrength) {
                _shakeOffset.value = offset
                delay(30)
            }
        }
    }

    fun getPathWordString(): String {
        val word = StringBuilder()
        for (coord in _selectedPath.value) {
            val tile = _gridState.value.getOrNull(coord.first)?.getOrNull(coord.second)
            if (tile != null) {
                word.append(tile.letter)
            }
        }
        return word.toString()
    }

    // Highly responsive solver-driven Hint Algorithm
    fun findAndHighlightHint() {
        _hintPath.value = emptyList()
        val currentGrid = _gridState.value

        // Run DFS sequentially across each cell block to uncover a valid spelled word
        for (r in 0 until ROWS) {
            for (c in 0 until COLS) {
                val traversedPath = mutableListOf<Pair<Int, Int>>()
                val sb = StringBuilder()
                val foundHint = solveDFS(r, c, traversedPath, sb, currentGrid)
                if (foundHint != null && foundHint.size >= 3) {
                    _hintPath.value = foundHint
                    // Play a quick chime to locate it
                    SoundEffects.playTick()
                    // Auto fade out hint outline after 4 seconds
                    CoroutineScope(Dispatchers.Main).launch {
                        delay(4000)
                        if (_hintPath.value == foundHint) {
                            _hintPath.value = emptyList()
                        }
                    }
                    return
                }
            }
        }
    }

    private fun solveDFS(
        r: Int,
        c: Int,
        visited: MutableList<Pair<Int, Int>>,
        sb: StringBuilder,
        currentGrid: List<List<Tile>>
    ): List<Pair<Int, Int>>? {
        if (visited.size >= 5) return null // Cut depth to 5 for instant real-time lookup times

        val tile = currentGrid.getOrNull(r)?.getOrNull(c) ?: return null
        visited.add(Pair(r, c))
        sb.append(tile.letter)

        val potentialWord = sb.toString()
        if (potentialWord.length >= 3 && WordDictionary.isValidWord(potentialWord)) {
            return visited.toList()
        }

        // Explore surrounding neighbors recursively
        for (dr in -1..1) {
            for (dc in -1..1) {
                if (dr == 0 && dc == 0) continue
                val nr = r + dr
                val nc = c + dc
                if (nr in 0 until ROWS && nc in 0 until COLS && !visited.contains(Pair(nr, nc))) {
                    val result = solveDFS(nr, nc, visited, sb, currentGrid)
                    if (result != null) return result
                }
            }
        }

        // Backtrack
        visited.removeAt(visited.size - 1)
        sb.setLength(sb.length - 1)
        return null
    }
}

class SwipeAndSpellViewModelFactory(private val context: Context) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(SwipeAndSpellViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return SwipeAndSpellViewModel(context) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}

// ==========================================
// 4. PRESENTATION & JETPACK COMPOSE UI
// ==========================================

@Composable
fun SwipeAndSpellGameScreen(viewModel: SwipeAndSpellViewModel) {
    val context = LocalContext.current
    val grid by viewModel.gridState.collectAsState(initial = emptyList())
    val path by viewModel.selectedPath.collectAsState(initial = emptyList())
    val touchOffset by viewModel.currentTouchPos.collectAsState(initial = null)
    val score by viewModel.score.collectAsState(initial = 0)
    val highScore by viewModel.highScore.collectAsState(initial = 0)
    val spelledCount by viewModel.wordsSpelledCount.collectAsState(initial = 0)
    val hintList by viewModel.hintPath.collectAsState(initial = emptyList())
    val shakeVal by viewModel.shakeOffset.collectAsState(initial = 0f)

    var showHelpDialog by remember { mutableStateOf(false) }
    var isMutedState by remember { mutableStateOf(SoundEffects.isMuted) }

    // Dynamic grid container sizes for absolute canvas centers calculation
    var gridWidth by remember { mutableStateOf(0f) }
    var gridHeight by remember { mutableStateOf(0f) }

    val activeSpelledWord = viewModel.getPathWordString()
    val isWordValid = activeSpelledWord.length >= 3 && WordDictionary.isValidWord(activeSpelledWord)

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = Color(0xFF0F0E1E) // Premium deep space obsidian background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {

            // Header Section: High Scores and Control Items
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Score Columns
                Column {
                    Text(
                        text = "SCORE",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 1.sp
                    )
                    Text(
                        text = "$score",
                        color = Color(0xFF10B981), // Pulsant Emerald Green
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.SansSerif,
                        modifier = Modifier.testTag("score_display")
                    )
                }

                // Middle stats
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "WORDS",
                        color = Color(0xFF94A3B8),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "$spelledCount",
                        color = Color(0xFF818CF8),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Best High Score Card
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "BEST",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 1.sp
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Star,
                            contentDescription = "High Score",
                            tint = Color(0xFFF59E0B),
                            modifier = Modifier
                                .size(18.dp)
                                .padding(end = 4.dp)
                        )
                        Text(
                            text = "$highScore",
                            color = Color(0xFFF59E0B), // Glowing Gold
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Black
                        )
                    }
                }
            }

            // Dynamic Action Control Panel
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF1E1B4B))
                    .padding(vertical = 4.dp, horizontal = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        isMutedState = !isMutedState
                        SoundEffects.isMuted = isMutedState
                    },
                    modifier = Modifier.testTag("toggle_sound_button")
                ) {
                    Text(
                        text = if (isMutedState) "🔇" else "🔊",
                        fontSize = 20.sp,
                        modifier = Modifier.padding(4.dp)
                    )
                }

                Text(
                    text = "SWIPE & SPELL",
                    color = Color.White,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 14.sp,
                    fontFamily = FontFamily.SansSerif,
                    letterSpacing = 1.5.sp,
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center
                )

                IconButton(
                    onClick = { showHelpDialog = true },
                    modifier = Modifier.testTag("help_dialog_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = "Game Rules Information",
                        tint = Color(0xFFC084FC)
                    )
                }

                IconButton(
                    onClick = { viewModel.resetBoard() },
                    modifier = Modifier.testTag("reset_board_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Reshuffle grid board",
                        tint = Color(0xFFF87171)
                    )
                }
            }

            // Active Word Spell Display
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        when {
                            activeSpelledWord.isEmpty() -> Color(0xFF13112B)
                            isWordValid -> Color(0xFF065F46) // Dark Emerald Green background for success validation
                            activeSpelledWord.length < 3 -> Color(0xFF312E81) // Deep Indigo
                            else -> Color(0xFF78350F) // Warm Amber background indicating invalid list spell
                        }
                    )
                    .border(
                        width = 1.dp,
                        color = when {
                            activeSpelledWord.isEmpty() -> Color(0xFF2E2A63)
                            isWordValid -> Color(0xFF34D399) // Success Neon Emerald stroke
                            activeSpelledWord.length < 3 -> Color(0xFF818CF8)
                            else -> Color(0xFFFBBF24) // Warning Amber stroke
                        },
                        shape = RoundedCornerShape(16.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (activeSpelledWord.isEmpty()) {
                    Text(
                        text = "DRAG NEIGHBOR TILES TO SPELL",
                        color = Color(0xFF64748B),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp,
                        fontFamily = FontFamily.Monospace
                    )
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = activeSpelledWord.chunked(1).joinToString(" • "),
                            color = Color.White,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 1.sp,
                            modifier = Modifier.padding(end = 8.dp)
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(
                                    when {
                                        isWordValid -> Color(0xFF10B981)
                                        activeSpelledWord.length < 3 -> Color(0xFF6366F1)
                                        else -> Color(0xFFFBBF24)
                                    }
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = when {
                                    isWordValid -> "VALID"
                                    activeSpelledWord.length < 3 -> "SHORT"
                                    else -> "INVALID"
                                },
                                color = Color.Black,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            // Core Interactive Puzzle Grid Canvas Wrapper
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 6.dp)
                    .aspectRatio(6f / 7f)
                    .offset { IntOffset(shakeVal.roundToInt(), 0) } // Physical screen shake offset
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF14132A))
                    .border(2.dp, Color(0xFF2B2857), RoundedCornerShape(16.dp))
                    .onGloballyPositioned { coordinates ->
                        gridWidth = coordinates.size.width.toFloat()
                        gridHeight = coordinates.size.height.toFloat()
                    }
                    .pointerInput(Unit) {
                        // Advanced Touch Pointer Gesture Logic
                        detectDragGesturesAfterLongPress(
                            onDragStart = { offset ->
                                if (gridWidth > 0 && gridHeight > 0) {
                                    val colWidth = gridWidth / COLS
                                    val rowHeight = gridHeight / ROWS
                                    val col = (offset.x / colWidth).toInt()
                                    val row = (offset.y / rowHeight).toInt()
                                    viewModel.handleDragStart(row, col)
                                    viewModel.updateTouchPos(offset)
                                }
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                val currentOffset = change.position
                                viewModel.updateTouchPos(currentOffset)

                                if (gridWidth > 0 && gridHeight > 0) {
                                    val colWidth = gridWidth / COLS
                                    val rowHeight = gridHeight / ROWS
                                    val col = (currentOffset.x / colWidth).toInt()
                                    val row = (currentOffset.y / rowHeight).toInt()
                                    viewModel.handleDragMove(row, col)
                                }
                            },
                            onDragEnd = {
                                viewModel.handleDragRelease()
                            },
                            onDragCancel = {
                                viewModel.handleDragRelease()
                            }
                        )
                    }
                    // Tap alternate input mapping gesture for standard easy swiping/taps
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onPress = { offset ->
                                if (gridWidth > 0 && gridHeight > 0) {
                                    val colWidth = gridWidth / COLS
                                    val rowHeight = gridHeight / ROWS
                                    val col = (offset.x / colWidth).toInt()
                                    val row = (offset.y / rowHeight).toInt()
                                    viewModel.handleDragStart(row, col)
                                    viewModel.updateTouchPos(offset)
                                    tryAwaitRelease()
                                    viewModel.handleDragRelease()
                                }
                            }
                        )
                    }
            ) {
                // Background Tile Matrix rendering
                Column(modifier = Modifier.fillMaxSize()) {
                    for (r in 0 until ROWS) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        ) {
                            for (c in 0 until COLS) {
                                val tile = grid.getOrNull(r)?.getOrNull(c)
                                val isSelected = path.contains(Pair(r, c))
                                val isFirstInSelected = path.firstOrNull() == Pair(r, c)
                                val isHintItem = hintList.contains(Pair(r, c))

                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .padding(3.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (tile != null) {
                                        TileItem(
                                            tile = tile,
                                            isSelected = isSelected,
                                            isFirst = isFirstInSelected,
                                            isHint = isHintItem
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Continuous Interactive SVG Canvas Layer: Glowing Connectors Line Draw
                if (path.isNotEmpty() && gridWidth > 0 && gridHeight > 0) {
                    val lineColor = when {
                        isWordValid -> Color(0xFF10B981) // Emerald validation completion
                        activeSpelledWord.length < 3 -> Color(0xFF818CF8) // Neutral neon violet
                        else -> Color(0xFFFBBF24) // Warning selection
                    }
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val cellW = size.width / COLS
                        val cellH = size.height / ROWS

                        // Generate the list of cell centers
                        val centers = path.map { coord: Pair<Int, Int> ->
                            Offset(
                                x = coord.second.toFloat() * cellW + (cellW / 2f),
                                y = coord.first.toFloat() * cellH + (cellH / 2f)
                            )
                        }

                        // Draw path line links between centers
                        if (centers.size >= 2) {
                            for (i in 0 until centers.size - 1) {
                                drawLine(
                                    color = lineColor,
                                    start = centers[i],
                                    end = centers[i + 1],
                                    strokeWidth = 8.dp.toPx(),
                                    cap = StrokeCap.Round
                                )
                                // Render faint glowing trace halo outline
                                drawLine(
                                    color = lineColor.copy(alpha = 0.25f),
                                    start = centers[i],
                                    end = centers[i + 1],
                                    strokeWidth = 18.dp.toPx(),
                                    cap = StrokeCap.Round
                                )
                            }
                        }

                        // Dynamic trailing line from final cell center index to active finger dragOffset
                        touchOffset?.let { currentFingerPos ->
                            centers.lastOrNull()?.let { finalCellCenter ->
                                drawLine(
                                    color = lineColor.copy(alpha = 0.8f),
                                    start = finalCellCenter,
                                    end = currentFingerPos,
                                    strokeWidth = 6.dp.toPx(),
                                    cap = StrokeCap.Round
                                )
                                // Outer trail pulse visual indicator
                                drawCircle(
                                    color = lineColor.copy(alpha = 0.5f),
                                    radius = 12.dp.toPx(),
                                    center = currentFingerPos
                                )
                            }
                        }
                    }
                }
            }

            // Footer Section: Integrated Hint Assistance Tools
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Clear state helper tool
                Button(
                    onClick = { viewModel.clearStats() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF27254A)),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.testTag("clear_game_score_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Restart game board",
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("RESTART", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }

                // AI hint assistant solver trigger
                Button(
                    onClick = { viewModel.findAndHighlightHint() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C3AED)), // Glowing lavender purple
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .testTag("get_hint_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Info, // Help symbol indicating hints
                        contentDescription = "Solve board hint indicator",
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (hintList.isNotEmpty()) "LOOK GRID SHINE!" else "FIND A WORD",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }

    // Interactive custom popup dialogue: Swipe Game Rules Instruction Pane
    if (showHelpDialog) {
        InstructionsDialog(onDismiss = { showHelpDialog = false })
    }
}

// Beautiful letter grid tile button
@Composable
fun TileItem(
    tile: Tile,
    isSelected: Boolean,
    isFirst: Boolean,
    isHint: Boolean
) {
    // Dynamic transition states on highlighting
    val tileScale by animateFloatAsState(
        targetValue = if (isSelected) 1.08f else 1.0f,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "tileScale"
    )

    // Glowing border pulses if word is highlighted by solver hint engine
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val hintBorderAlpha by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 800, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseAlpha"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .scale(tileScale)
            .shadow(
                elevation = if (isSelected) 8.dp else 2.dp,
                shape = RoundedCornerShape(12.dp)
            )
            .clip(RoundedCornerShape(12.dp))
            .background(
                brush = when (tile.type) {
                    TileType.FIRE -> Brush.verticalGradient(
                        colors = listOf(Color(0xFFEA580C), Color(0xFFB91C1C)) // Fiery hot gradient
                    )
                    TileType.LIGHTNING -> Brush.verticalGradient(
                        colors = listOf(Color(0xFF06B6D4), Color(0xFF0369A1)) // Electrified teal gradient
                    )
                    TileType.NORMAL -> {
                        if (isSelected) {
                            if (isFirst) {
                                Brush.verticalGradient(listOf(Color(0xFF818CF8), Color(0xFF4F46E5))) // Lavender root highlight
                            } else {
                                Brush.verticalGradient(listOf(Color(0xFF475569), Color(0xFF334155))) // Selected grayish indigo
                            }
                        } else {
                            Brush.verticalGradient(listOf(Color(0xFF1E293B), Color(0xFF0F172A))) // Default modern dark slate card
                        }
                    }
                }
            )
            .border(
                width = when {
                    isSelected -> 2.dp
                    isHint -> 3.dp
                    tile.multiplier > 1 -> 1.5.dp
                    else -> 1.dp
                },
                color = when {
                    isSelected -> Color(0xFF818CF8) // Electric purple boundary on swiped
                    isHint -> Color(0xFFF59E0B).copy(alpha = hintBorderAlpha) // Golden pulse for hints
                    tile.multiplier > 1 -> Color(0xFFFBBF24) // Gold outline for multipliers
                    tile.type == TileType.FIRE -> Color(0xFFFDBA74) // Fiery orange outline
                    tile.type == TileType.LIGHTNING -> Color(0xFF67E8F9) // Electrical cyan outline
                    else -> Color(0xFF334155) // Default slate trim
                },
                shape = RoundedCornerShape(12.dp)
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = tile.letter.toString(),
                color = if (tile.type == TileType.NORMAL) Color.White else Color.Black,
                fontSize = 24.sp,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.SansSerif
            )
        }

        // Inner Power-up Badge Overlays
        when (tile.type) {
            TileType.FIRE -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(4.dp),
                    contentAlignment = Alignment.TopEnd
                ) {
                    Text("🔥", fontSize = 10.sp)
                }
            }
            TileType.LIGHTNING -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(4.dp),
                    contentAlignment = Alignment.TopEnd
                ) {
                    Text("⚡", fontSize = 10.sp)
                }
            }
            TileType.NORMAL -> {
                // If multiplier is present (>1), paint tiny multiplier flag in corner
                if (tile.multiplier > 1) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Text(
                            text = "${tile.multiplier}x",
                            color = Color(0xFFFBBF24),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }
    }
}

// Custom rules visual pane layout
@Composable
fun InstructionsDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "SWIPE & SPELL MANIFESTO",
                color = Color.White,
                fontWeight = FontWeight.Black,
                fontSize = 18.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.testTag("help_dialog_title")
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Welcome Creator! Swipe & Spell is an elite arcade word-match hybrid. Here is how you play:",
                    color = Color(0xFFD1D5DB),
                    fontSize = 12.sp,
                )

                Divider(color = Color(0xFF374151))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("👉", fontSize = 16.sp, modifier = Modifier.padding(end = 8.dp))
                    Text(
                        text = "Touch and drag a continuous line in any direction (even diagonal!) through neighboring tiles to spell valid English words.",
                        color = Color(0xFFE5E7EB),
                        fontSize = 12.sp
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("🔥", fontSize = 16.sp, modifier = Modifier.padding(end = 8.dp))
                    Text(
                        text = "5-letter words generate a FIRE TILE inside the grid. Dragging through it triggers a massive 3x3 fiery bomb blast!",
                        color = Color(0xFFFDBA74),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("⚡", fontSize = 16.sp, modifier = Modifier.padding(end = 8.dp))
                    Text(
                        text = "6+ letter word masterpieces generate a LIGHTNING TILE, releasing a surge that clears its full Row AND Column!",
                        color = Color(0xFF67E8F9),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("💡", fontSize = 16.sp, modifier = Modifier.padding(end = 8.dp))
                    Text(
                        text = "Stuck? Tap the 'FIND A WORD' button to search the grid and flash a valid word pathway!",
                        color = Color(0xFFFCD34D),
                        fontSize = 11.sp
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C3AED)),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.testTag("dismiss_help_button")
            ) {
                Text("LET'S PLAY!", color = Color.White)
            }
        },
        containerColor = Color(0xFF1E1B4B),
        shape = RoundedCornerShape(16.dp)
    )
}
