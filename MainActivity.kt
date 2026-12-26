package com.purplemusic.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.audiofx.Equalizer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private val Purple = Color(0xFFB18AFF)
private val Deep = Color(0xFF170D2C)
private val Panel = Color(0xFF2A1B45)

data class Track(
    val id: Long,
    val uri: String,
    val title: String,
    val artist: String,
    val album: String,
    val duration: Long,
    val dateAdded: Long,
    val artwork: String? = null
)

enum class PlayMode(val label: String) {
    FORWARD("Прямой"), REVERSE("Обратный"), SHUFFLE("Случайный"),
    ONE("Зациклить трек"), ALL("Зациклить список"), SELECTED("Зациклить выбранный список")
}

class MainActivity : ComponentActivity() {
    private var controller: MediaController? = null
    private var controllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture?.addListener({
            runCatching { controller = controllerFuture?.get() }
            setContent { PurpleMusicApp(controller) }
        }, ContextCompat.getMainExecutor(this))
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 44)
        }
    }

    override fun onDestroy() {
        controller?.release()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PurpleMusicApp(player: MediaController?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("purple_music", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf("Музыка") }
    var library by remember { mutableStateOf(listOf<Track>()) }
    var favorites by remember { mutableStateOf(setOf<Long>()) }
    var selectedLoop by remember { mutableStateOf(setOf<Long>()) }
    var currentId by remember { mutableStateOf<Long?>(prefs.getLong("last_track", -1L).takeIf { it >= 0L }) }
    var restoredLastTrack by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(PlayMode.FORWARD) }
    var sort by remember { mutableStateOf("Добавлены недавно") }
    var query by remember { mutableStateOf("") }
    var lyricQuery by remember { mutableStateOf("") }
    var lyricText by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf(listOf<Track>()) }
    var status by remember { mutableStateOf("Сканируем музыку устройства…") }
    var editTrack by remember { mutableStateOf<Track?>(null) }
    var editTitle by remember { mutableStateOf("") }
    var editArtist by remember { mutableStateOf("") }
    var editAlbum by remember { mutableStateOf("") }
    var editArtwork by remember { mutableStateOf("") }
    var showEqualizer by remember { mutableStateOf(false) }
    var equalizer by remember { mutableStateOf<Equalizer?>(null) }
    var bandValues by remember {
        mutableStateOf(runCatching {
            val a = JSONArray(prefs.getString("eq_bands", "[0,0,0,0,0]"))
            (0 until 5).map { a.optDouble(it, 0.0).toFloat().coerceIn(-1f, 1f) }
        }.getOrDefault(listOf(0f,0f,0f,0f,0f)))
    }
    var customBg by remember { mutableStateOf(prefs.getString("background", null)) }
    var playerPosition by remember { mutableLongStateOf(0L) }
    var playerDuration by remember { mutableLongStateOf(0L) }

    fun persist() {
        prefs.edit()
            .putString("favorites", JSONArray(favorites.toList()).toString())
            .putString("selected", JSONArray(selectedLoop.toList()).toString())
            .putString("order", JSONArray(library.map { it.id }).toString())
            .putString("edits", prefs.getString("edits", "{}"))
            .putString("mode", mode.name)
            .putString("sort", sort)
            .apply()
    }

    fun scanMusic() {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) {
            status = "Нужно разрешение на чтение аудиофайлов"
            return
        }
        val found = mutableListOf<Track>()
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.DATE_ADDED
        )
        runCatching {
            context.contentResolver.query(
                collection, projection, "${MediaStore.Audio.Media.IS_MUSIC} != 0", null,
                "${MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val uri = Uri.withAppendedPath(collection, id.toString()).toString()
                    found.add(Track(id, uri, cursor.getString(titleCol) ?: "Без названия",
                        cursor.getString(artistCol)?.takeUnless { it == "<unknown>" } ?: "Неизвестный исполнитель",
                        cursor.getString(albumCol)?.takeUnless { it == "<unknown>" } ?: "Без альбома",
                        cursor.getLong(durationCol), cursor.getLong(dateCol)))
                }
            }
        }.onFailure { status = "Не удалось прочитать музыку: ${it.message}" }
        val edits = runCatching { JSONObject(prefs.getString("edits", "{}") ?: "{}") }.getOrElse { JSONObject() }
        val edited = found.map { t ->
            val e = edits.optJSONObject(t.id.toString())
            if (e == null) t else t.copy(
                title = e.optString("title", t.title),
                artist = e.optString("artist", t.artist),
                album = e.optString("album", t.album),
                artwork = e.optString("artwork", "").ifBlank { null }
            )
        }
        val savedOrder = runCatching {
            val a = JSONArray(prefs.getString("order", "[]"))
            (0 until a.length()).map { a.getLong(it) }
        }.getOrDefault(emptyList())
        library = edited.sortedBy { t -> savedOrder.indexOf(t.id).let { if (it < 0) Int.MAX_VALUE else it } }
        favorites = runCatching {
            val a = JSONArray(prefs.getString("favorites", "[]")); (0 until a.length()).map { a.getLong(it) }.toSet()
        }.getOrDefault(emptySet())
        selectedLoop = runCatching {
            val a = JSONArray(prefs.getString("selected", "[]")); (0 until a.length()).map { a.getLong(it) }.toSet()
        }.getOrDefault(emptySet())
        mode = runCatching { PlayMode.valueOf(prefs.getString("mode", "FORWARD") ?: "FORWARD") }.getOrDefault(PlayMode.FORWARD)
        sort = prefs.getString("sort", "Добавлены недавно") ?: "Добавлены недавно"
        status = "Найдено аудиофайлов: ${library.size}"
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanMusic() else status = "Без разрешения Android не может показать музыку"
    }
    val artworkPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && editTrack != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            editArtwork = uri.toString()
        }
    }
    val bgPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            customBg = uri.toString()
            prefs.edit().putString("background", uri.toString()).apply()
        }
    }

    LaunchedEffect(Unit) {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) scanMusic()
        else permissionLauncher.launch(permission)
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                currentId = mediaItem?.mediaId?.toLongOrNull()
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                playerDuration = player?.duration?.coerceAtLeast(0L) ?: 0L
            }
        }
        player?.addListener(listener)
        onDispose { player?.removeListener(listener) }
    }
    LaunchedEffect(player, isPlaying) {
        while (true) {
            playerPosition = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
            playerDuration = player?.duration?.coerceAtLeast(0L) ?: 0L
            if (currentId != null) {
                prefs.edit().putLong("last_track", currentId!!).putLong("last_position", playerPosition).apply()
            }
            kotlinx.coroutines.delay(500)
        }
    }

    LaunchedEffect(library, player) {
        if (!restoredLastTrack && library.isNotEmpty() && player != null) {
            val savedId = prefs.getLong("last_track", -1L)
            val savedTrack = library.firstOrNull { it.id == savedId }
            if (savedTrack != null) {
                player.setMediaItem(MediaItem.Builder().setMediaId(savedTrack.id.toString()).setUri(savedTrack.uri)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(savedTrack.title).setArtist(savedTrack.artist)
                        .setAlbumTitle(savedTrack.album).setArtworkUri(savedTrack.artwork?.let { Uri.parse(it) }).build()).build())
                player.prepare()
                player.seekTo(prefs.getLong("last_position", 0L))
                currentId = savedTrack.id
            }
            restoredLastTrack = true
        }
    }

    fun mediaItem(t: Track) = MediaItem.Builder().setMediaId(t.id.toString()).setUri(t.uri)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(t.title).setArtist(t.artist).setAlbumTitle(t.album)
            .setArtworkUri(t.artwork?.let { Uri.parse(it) }).build()).build()

    fun startTrack(track: Track, queue: List<Track> = library) {
        val ordered = when (mode) {
            PlayMode.REVERSE -> queue.reversed()
            PlayMode.SHUFFLE -> queue.shuffled()
            PlayMode.SELECTED -> queue.filter { selectedLoop.contains(it.id) }
            else -> queue
        }.ifEmpty { listOf(track) }
        val index = ordered.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        player?.setMediaItems(ordered.map { mediaItem(it) }, index, 0L)
        player?.repeatMode = when (mode) {
            PlayMode.ONE -> Player.REPEAT_MODE_ONE
            PlayMode.ALL, PlayMode.SELECTED -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        player?.prepare()
        player?.play()
        currentId = track.id
    }

    fun changeMode(next: PlayMode) {
        mode = next
        player?.shuffleModeEnabled = next == PlayMode.SHUFFLE
        player?.repeatMode = when(next) {
            PlayMode.ONE -> Player.REPEAT_MODE_ONE
            PlayMode.ALL, PlayMode.SELECTED -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        if (next == PlayMode.SELECTED && selectedLoop.isEmpty()) status = "Сначала отметь песни для выбранного списка"
        persist()
    }

    fun saveTrackEdit() {
        val t = editTrack ?: return
        val edits = runCatching { JSONObject(prefs.getString("edits", "{}") ?: "{}") }.getOrElse { JSONObject() }
        edits.put(t.id.toString(), JSONObject().put("title", editTitle).put("artist", editArtist)
            .put("album", editAlbum).put("artwork", editArtwork))
        prefs.edit().putString("edits", edits.toString()).apply()
        library = library.map { if (it.id == t.id) it.copy(title=editTitle, artist=editArtist, album=editAlbum, artwork=editArtwork.ifBlank { null }) else it }
        editTrack = null
        status = "Изменения трека сохранены в Purple Music"
    }

    val visible = when(tab) {
        "Моё" -> library.filter { favorites.contains(it.id) }
        else -> when(sort) {
            "По альбомам" -> library.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.album }.thenBy { it.title })
            "По авторам" -> library.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.artist }.thenBy { it.title })
            "По названию" -> library.sortedBy { it.title.lowercase() }
            else -> library.sortedByDescending { it.dateAdded }
        }
    }
    val bg = Brush.linearGradient(listOf(Color(0xFF26104A), Color(0xFF56318A), Color(0xFF21113D)))

    Box(Modifier.fillMaxSize().background(bg)) {
        customBg?.let { AsyncImage(model=it, contentDescription=null, modifier=Modifier.fillMaxSize()) }
        Box(Modifier.fillMaxSize().background(Color(0xCC160D2C)))
        Scaffold(containerColor=Color.Transparent, bottomBar={
            NavigationBar(containerColor=Color(0xFF1C1230)) {
                listOf("Музыка" to Icons.Default.MusicNote, "Моё" to Icons.Default.Favorite,
                    "Поиск" to Icons.Default.Search, "Тексты" to Icons.Default.MenuBook, "Плеер" to Icons.Default.Headphones).forEach { (name, icon) ->
                    NavigationBarItem(selected=tab==name, onClick={tab=name}, icon={Icon(icon,null)},
                        label={Text(name)}, colors=NavigationBarItemDefaults.colors(selectedIconColor=Purple, selectedTextColor=Purple,
                            indicatorColor=Panel, unselectedIconColor=Color.LightGray, unselectedTextColor=Color.LightGray))
                }
            }
        }) { pad ->
            Column(Modifier.fillMaxSize().padding(pad).padding(horizontal=16.dp)) {
                Row(Modifier.fillMaxWidth().padding(top=14.dp,bottom=10.dp), verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("PURPLE MUSIC", color=Color.White, fontWeight=FontWeight.Bold, letterSpacing=2.sp)
                        Text("Твоя музыка. Твои правила.", color=Color(0xFFD4C2F5), fontSize=12.sp)
                    }
                    IconButton(onClick={bgPicker.launch("image/*")}) { Icon(Icons.Default.Wallpaper, "Изменить фон", tint=Color.White) }
                    IconButton(onClick={scanMusic()}) { Icon(Icons.Default.Refresh, "Обновить библиотеку", tint=Color.White) }
                }
                when(tab) {
                    "Музыка", "Моё" -> {
                        Text(if(tab=="Моё") "Избранное" else "Вся музыка", color=Color.White, fontSize=24.sp, fontWeight=FontWeight.Bold)
                        if(tab=="Музыка") {
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                var expanded by remember { mutableStateOf(false) }
                                Box {
                                    TextButton(onClick={expanded=true}) { Text("Сортировка: $sort", color=Purple); Icon(Icons.Default.ArrowDropDown,null,tint=Purple) }
                                    DropdownMenu(expanded=expanded,onDismissRequest={expanded=false}) {
                                        listOf("Добавлены недавно","По альбомам","По авторам","По названию").forEach { option ->
                                            DropdownMenuItem(text={Text(option)},onClick={sort=option;expanded=false;persist()})
                                        }
                                    }
                                }
                                Spacer(Modifier.weight(1f))
                                Text("${library.size} треков", color=Color.LightGray, fontSize=12.sp)
                            }
                        } else Text("Треки, которые ты добавила в избранное", color=Color.LightGray, fontSize=12.sp)
                        Text(status, color=Color.LightGray, fontSize=11.sp, modifier=Modifier.padding(bottom=6.dp))
                        LazyColumn(Modifier.weight(1f), contentPadding=PaddingValues(bottom=10.dp)) {
                            items(visible, key={it.id}) { track ->
                                TrackRow(track, favorites.contains(track.id), selectedLoop.contains(track.id), currentId==track.id,
                                    onPlay={ startTrack(track, if(mode==PlayMode.SELECTED) library.filter { selectedLoop.contains(it.id) } else library) },
                                    onFavorite={
                                        favorites = if(favorites.contains(track.id)) favorites-track.id else favorites+track.id
                                        persist()
                                    },
                                    onSelect={
                                        selectedLoop = if(selectedLoop.contains(track.id)) selectedLoop-track.id else selectedLoop+track.id
                                        persist()
                                    },
                                    onEdit={
                                        editTrack=track; editTitle=track.title; editArtist=track.artist
                                        editAlbum=track.album; editArtwork=track.artwork.orEmpty()
                                    },
                                    onMove={delta ->
                                        val idx=library.indexOfFirst { it.id==track.id }
                                        val target=(idx+delta).coerceIn(0,library.lastIndex)
                                        if(idx>=0 && target!=idx) {
                                            val m=library.toMutableList(); val item=m.removeAt(idx); m.add(target,item); library=m; persist()
                                        }
                                    })
                            }
                        }
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            var modeExpanded by remember { mutableStateOf(false) }
                            Box(Modifier.weight(1f)) {
                                OutlinedButton(onClick={modeExpanded=true}, modifier=Modifier.fillMaxWidth()) {
                                    Icon(Icons.Default.Repeat,null); Spacer(Modifier.width(6.dp)); Text(mode.label, maxLines=1)
                                }
                                DropdownMenu(expanded=modeExpanded,onDismissRequest={modeExpanded=false}) {
                                    PlayMode.values().forEach { m -> DropdownMenuItem(text={Text(m.label)},onClick={changeMode(m);modeExpanded=false}) }
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(onClick={showEqualizer=true}) { Icon(Icons.Default.Equalizer,null); Text("EQ") }
                        }
                    }
                    "Плеер" -> {
                        val now = library.firstOrNull { it.id==currentId }
                        AsyncImage(model=now?.artwork ?: "https://cataas.com/cat?width=600&height=600",
                            contentDescription="Обложка трека или кот", modifier=Modifier.fillMaxWidth().padding(horizontal=30.dp)
                                .aspectRatio(1f).clip(RoundedCornerShape(24.dp)).background(Panel))
                        Spacer(Modifier.height(16.dp))
                        Text(now?.title ?: "Ничего не играет", color=Color.White, fontSize=22.sp, fontWeight=FontWeight.Bold,
                            modifier=Modifier.align(Alignment.CenterHorizontally), maxLines=1, overflow=TextOverflow.Ellipsis)
                        Text(now?.artist ?: "Выбери песню", color=Color(0xFFD4C2F5), modifier=Modifier.align(Alignment.CenterHorizontally))
                        Slider(value=if(playerDuration>0) playerPosition.toFloat().coerceIn(0f,playerDuration.toFloat()) else 0f,
                            onValueChange={ player?.seekTo(it.toLong()) }, valueRange=0f..(playerDuration.coerceAtLeast(1L).toFloat()),
                            colors=SliderDefaults.colors(thumbColor=Purple,activeTrackColor=Purple))
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text(timeText(playerPosition),color=Color.LightGray,fontSize=11.sp)
                            Text(timeText(playerDuration),color=Color.LightGray,fontSize=11.sp)
                        }
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly,verticalAlignment=Alignment.CenterVertically) {
                            IconButton(onClick={player?.seekToPreviousMediaItem()}) { Icon(Icons.Default.SkipPrevious,null,tint=Color.White) }
                            FilledIconButton(onClick={if(player?.isPlaying==true) player.pause() else player?.play()},
                                modifier=Modifier.size(72.dp),colors=IconButtonDefaults.filledIconButtonColors(containerColor=Purple)) {
                                Icon(if(isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,null,tint=Color.White,modifier=Modifier.size(38.dp))
                            }
                            IconButton(onClick={player?.seekToNextMediaItem()}) { Icon(Icons.Default.SkipNext,null,tint=Color.White) }
                        }
                        Text("Режим: ${mode.label}",color=Purple,modifier=Modifier.align(Alignment.CenterHorizontally))
                        Spacer(Modifier.height(10.dp))
                        Button(onClick={tab="Музыка"},modifier=Modifier.fillMaxWidth(),colors=ButtonDefaults.buttonColors(containerColor=Purple)) { Text("Открыть библиотеку") }
                    }
                    "Поиск" -> {
                        var searching by remember { mutableStateOf(false) }
                        Text("Найти музыку",color=Color.White,fontSize=24.sp,fontWeight=FontWeight.Bold)
                        OutlinedTextField(query,{query=it},modifier=Modifier.fillMaxWidth(),placeholder={Text("Название песни или исполнитель")},singleLine=true)
                        Button(onClick={
                            if(query.isNotBlank()) scope.launch {
                                searching=true
                                val result=withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    runCatching {
                                        val u=java.net.URL("https://itunes.apple.com/search?term="+java.net.URLEncoder.encode(query,"UTF-8")+"&entity=song&limit=25")
                                        val json=org.json.JSONObject(u.openStream().bufferedReader().use{it.readText()})
                                        val a=json.getJSONArray("results")
                                        (0 until a.length()).map { i ->
                                            val o=a.getJSONObject(i)
                                            Track(-i.toLong()-1,"",o.optString("trackName"),o.optString("artistName"),
                                                o.optString("collectionName"),0,0,o.optString("artworkUrl100").replace("100x100bb","600x600bb"))
                                        }
                                    }.getOrDefault(emptyList())
                                }
                                searchResults=result; searching=false
                            }
                        },modifier=Modifier.fillMaxWidth(),colors=ButtonDefaults.buttonColors(containerColor=Purple)) {
                            Text(if(searching) "Ищем…" else "Искать песни")
                        }
                        LazyColumn {
                            items(searchResults) { t ->
                                Row(Modifier.fillMaxWidth().padding(vertical=5.dp).background(Panel,RoundedCornerShape(12.dp)).padding(10.dp),
                                    verticalAlignment=Alignment.CenterVertically) {
                                    AsyncImage(model=t.artwork ?: "https://cataas.com/cat?width=100&height=100",contentDescription=null,
                                        modifier=Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)))
                                    Column(Modifier.weight(1f).padding(horizontal=10.dp)) {
                                        Text(t.title,color=Color.White,maxLines=1); Text(t.artist,color=Color.LightGray,fontSize=12.sp)
                                    }
                                    Text("Каталог",color=Purple,fontSize=11.sp)
                                }
                            }
                        }
                    }
                    "Тексты" -> {
                        Text("Тексты песен",color=Color.White,fontSize=24.sp,fontWeight=FontWeight.Bold)
                        Text("Формат: Исполнитель - Название песни",color=Color.LightGray,fontSize=12.sp)
                        OutlinedTextField(lyricQuery,{lyricQuery=it},modifier=Modifier.fillMaxWidth(),placeholder={Text("Например: Adele - Hello")})
                        Button(onClick={
                            if(lyricQuery.isNotBlank()) scope.launch {
                                lyricText="Ищем текст…"
                                lyricText=withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    runCatching {
                                        val p=lyricQuery.split(" - ",limit=2)
                                        val a=java.net.URLEncoder.encode(p[0],"UTF-8")
                                        val s=java.net.URLEncoder.encode(p.getOrElse(1){p[0]},"UTF-8")
                                        val url=java.net.URL("https://api.lyrics.ovh/v1/$a/$s")
                                        org.json.JSONObject(url.openStream().bufferedReader().use{it.readText()}).optString("lyrics")
                                    }.getOrDefault("Текст не найден или сервис недоступен.")
                                }
                            }
                        },modifier=Modifier.fillMaxWidth(),colors=ButtonDefaults.buttonColors(containerColor=Purple)) { Text("Найти текст") }
                        Text(lyricText,color=Color.White,lineHeight=23.sp,modifier=Modifier.padding(top=14.dp))
                    }
                }
            }
        }
    }

    if(editTrack!=null) AlertDialog(
        onDismissRequest={editTrack=null},
        title={Text("Настройки трека")},
        text={
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(editTitle,{editTitle=it},label={Text("Название")},singleLine=true)
                OutlinedTextField(editArtist,{editArtist=it},label={Text("Исполнитель")},singleLine=true)
                OutlinedTextField(editAlbum,{editAlbum=it},label={Text("Альбом")},singleLine=true)
                OutlinedTextField(editArtwork,{editArtwork=it},label={Text("Ссылка на обложку")},singleLine=true)
                TextButton(onClick={artworkPicker.launch("image/*")}) { Icon(Icons.Default.Image,null); Text("Выбрать обложку с телефона") }
            }
        },
        confirmButton={TextButton(onClick={saveTrackEdit}) { Text("Сохранить") }},
        dismissButton={TextButton(onClick={editTrack=null}) { Text("Отмена") }}
    )

    if(showEqualizer) AlertDialog(
        onDismissRequest={showEqualizer=false},
        title={Text("Эквалайзер")},
        text={
            Column {
                Text("Пять полос эквалайзера Android",fontSize=12.sp)
                bandValues.forEachIndexed { index, value ->
                    Text(listOf("60 Hz","230 Hz","910 Hz","3.6 kHz","14 kHz")[index],fontSize=12.sp)
                    Slider(value=value, onValueChange={ v ->
                        bandValues=bandValues.toMutableList().also { it[index]=v }
                        prefs.edit().putString("eq_bands", JSONArray(bandValues.map { it.toDouble() }).toString()).apply()
                        runCatching {
                            val eq=equalizer ?: Equalizer(0,0).also { e -> e.enabled=true; equalizer=e }
                            if(index<eq.numberOfBands) {
                                val range=eq.bandLevelRange
                                eq.setBandLevel(index.toShort(), (range[0]+((v+1f)/2f)*(range[1]-range[0])).toInt().toShort())
                            }
                        }
                    }, valueRange=-1f..1f)
                }
                Text("Эквалайзер зависит от поддержки аудиоэффектов устройством.",fontSize=11.sp,color=Color.Gray)
            }
        },
        confirmButton={TextButton(onClick={showEqualizer=false}) { Text("Готово") }}
    )
}

@Composable
private fun TrackRow(
    track: Track, favorite: Boolean, selected: Boolean, current: Boolean,
    onPlay:()->Unit, onFavorite:()->Unit, onSelect:()->Unit, onEdit:()->Unit, onMove:(Int)->Unit
) {
    Row(Modifier.fillMaxWidth().padding(vertical=4.dp).clip(RoundedCornerShape(13.dp))
        .background(if(current) Color(0xFF49306D) else Panel).padding(horizontal=8.dp,vertical=5.dp),
        verticalAlignment=Alignment.CenterVertically) {
        AsyncImage(model=track.artwork ?: "https://cataas.com/cat?width=100&height=100",contentDescription="Обложка",
            modifier=Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)).clickable { onPlay() })
        Column(Modifier.weight(1f).clickable { onPlay() }.padding(horizontal=9.dp)) {
            Text(track.title,color=Color.White,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text("${track.artist} • ${track.album}",color=Color.LightGray,fontSize=11.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
        }
        IconButton(onClick=onFavorite) { Icon(if(favorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,null,tint=Purple) }
        IconButton(onClick=onSelect) { Icon(Icons.Default.CheckCircle,null,tint=if(selected) Purple else Color.Gray) }
        var menu by remember { mutableStateOf(false) }
        Box {
            IconButton(onClick={menu=true}) { Icon(Icons.Default.MoreVert,null,tint=Color.White) }
            DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                DropdownMenuItem(text={Text("Настроить трек")},onClick={menu=false;onEdit()})
                DropdownMenuItem(text={Text("Выше в списке")},onClick={menu=false;onMove(-1)})
                DropdownMenuItem(text={Text("Ниже в списке")},onClick={menu=false;onMove(1)})
            }
        }
    }
}

private fun timeText(ms: Long): String {
    val total=(ms/1000).coerceAtLeast(0)
    return "%d:%02d".format(total/60,total%60)
}
