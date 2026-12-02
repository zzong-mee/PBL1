package com.guideeye.app.audio

import android.content.Context
import android.media.*
import android.os.*
import com.guideeye.app.R
import java.util.concurrent.Executors

/** Fixed scan timeline. Missing/expired/render-late cells are silent, never replayed as a burst. */
class RadarScanController(context: Context, private val selective: Boolean = false,
    nearestSurface: Boolean = false,
    private val status: (Int, Int, Int) -> Unit) {
    private val main=Handler(Looper.getMainLooper())
    private val worker=Executors.newSingleThreadExecutor()
    private val manager=context.getSystemService(AudioManager::class.java)
    private val attrs=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private var bank:SpatialHrirBank?=null
    private var closed=false
    private var token=0
    private var points=emptyList<SpatialTarget>()
    private val selection = SelectiveSpatialPolicy(nearestSurface)
    private val schedule = SelectiveSweep()
    private var maximumRangeMm = 2000
    private var regions = emptyList<SelectiveSpatialPolicy.Region>()
    private data class Sound(val direction: Int, val danger: Boolean = false, val durationMs: Int = 20, val human: Boolean = false)
    private data class Warning(val sound: Sound, val validUntil: Long)
    private var warning: Warning? = null
    private var warningMuted = false
    private var humanCells = emptyMap<Pair<String, Int>, Pair<Int, Long>>()
    fun setHumanCells(cells: List<com.guideeye.app.fusion.ProjectedCellAssociator.CellMatch>) {
        humanCells = cells.filter { it.classId == 0 }.associate {
            ( (if (it.sensor == 0) "A" else "B") to it.zone) to (it.distanceMm to (it.observedAtMs + 500L))
        }
    }
    private var warningEndsAt = 0L
    private var directions = emptyMap<Int, Sound>()
    private var playingRegion: Int? = null
    private val cache = linkedMapOf<Sound, ShortArray>()
    private val requested = mutableSetOf<Sound>()
    private var track:AudioTrack?=null
    private var origin=0L
    private var cycle=-1L
    private var slot=-1
    private var plan=emptySet<Int>()
    private var played=0
    private var lastPlayed=-1
    private var announced=-1L
    var limit=3; private set
    var enabled=false; private set
    private val focus:AudioFocusRequest=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs).setOnAudioFocusChangeListener({ c->if(enabled && c!=AudioManager.AUDIOFOCUS_GAIN)stop(R.string.hrtf_focus_lost) },main).build()
    init {
        worker.execute {
            try {
                val loaded=SpatialHrirBank(context.assets.open("hrtf/kemar-spatial.bin").use{it.readBytes()})
                main.post { if(!closed){bank=loaded;status(R.string.radar_ready,0,0)} }
            }catch(e:Exception){ main.post{if(!closed)status(R.string.hrtf_error,0,0)} }
        }
    }
    fun setLimit(value: Int) {
        require(if (selective) value in 1..5 else value in listOf(1, 3, 5, 16))
        limit = value
    }

    fun setMaximumRange(mm: Int) {
        require(mm in 1..4000)
        maximumRangeMm = mm
    }
    fun offer(values: List<SpatialTarget>, receivedAt: Long = 0L) {
        if(!enabled)return
        points=values.filter{it.validUntil>=SystemClock.elapsedRealtime()}
        val engine=bank ?: return
        val now = SystemClock.elapsedRealtime()
        val wanted = if (selective) {
            regions = selection.select(points.filter { it.point.rangeMm <= maximumRangeMm },
                receivedAt, now, limit)
            directions = regions.associate {
                val human = it.cells.count { cell ->
                    humanCells[cell.sensor to cell.point.zone]?.let { match ->
                        match.second >= now && kotlin.math.abs(match.first - cell.point.rangeMm) <= 200
                    } == true
                } * 2 >= it.cells.size
                it.id to Sound(engine.nearest(it.azimuth, it.elevation), durationMs = 60, human = human)
            }
            if (playingRegion != null && playingRegion !in directions) silence()
            directions.values.toSet()
        } else RadarScanPolicy.candidates(points, now).values
            .map { Sound(engine.nearest(it.point.azimuthDegrees, it.point.elevationDegrees)) }.toSet()
        wanted.forEach { prepare(engine, it) }
    }

    /** Suppress automatic beeps while spoken risk alerts are active. */
    fun setWarningMuted(muted: Boolean) {
        if (warningMuted == muted) return
        warningMuted = muted
        warning = null
        warningEndsAt = 0L
        schedule.reset()
        silence()
    }

    fun warn(azimuth: Double, elevation: Double, validUntil: Long) {
        val engine = bank ?: return
        if (!enabled || !selective || validUntil < SystemClock.elapsedRealtime()) return
        val sound = Sound(engine.nearest(azimuth, elevation), danger = true)
        silence()
        schedule.reset()
        warningEndsAt = 0L
        warning = Warning(sound, validUntil)
        prepare(engine, sound)
    }

    private fun prepare(engine: SpatialHrirBank, sound: Sound) {
        if (sound !in cache && requested.add(sound)) {
            val generation = token
            worker.execute {
                try {
                    val rendered = if (sound.danger) engine.renderDanger(sound.direction)
                        else if (sound.human) engine.renderHuman(sound.direction, sound.durationMs)
                        else engine.render(sound.direction, sound.durationMs)
                    main.post {
                        if(!closed && generation==token){
                            requested.remove(sound)
                            if(cache.size>=64)cache.remove(cache.keys.first())
                            cache[sound] = rendered
                        }
                    }
                }catch(e:Exception){main.post{if(!closed && generation==token)stop(R.string.hrtf_error)}}
            }
        }
    }
    private fun silence() {
        runCatching { track?.stop() }
        playingRegion = null
    }
    fun invalidate(){
        humanCells = emptyMap()
        points=emptyList();plan=emptySet()
        selection.reset()
        schedule.reset()
        warning = null
        warningEndsAt = 0L
        regions = emptyList()
        directions = emptyMap()
        silence()
        if(enabled)status(R.string.radar_waiting,0,0)
    }
    fun start(){
        if(enabled || closed)return
        if(bank==null){status(R.string.hrtf_preparing,0,0);return}
        try{
            if(manager.requestAudioFocus(focus)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED){status(R.string.hrtf_focus_lost,0,0);return}
            enabled=true;cycle=-1;slot=-1;announced=-1;played=0
            origin=SystemClock.uptimeMillis()+200 // Warm-up only; subsequent cycles stay exactly 1s.
            status(R.string.radar_waiting,0,0);main.postAtTime(tick,origin)
        }catch(e:Exception){stop(R.string.hrtf_error)}
    }
    private fun play(samples:ShortArray,gain:Float){
        runCatching{track?.stop()};track?.release();track=null
        val audio=AudioTrack.Builder().setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size*2).build()
        try{
            check(audio.state==AudioTrack.STATE_NO_STATIC_DATA || audio.state==AudioTrack.STATE_INITIALIZED)
            check(audio.write(samples,0,samples.size)==samples.size)
            check(audio.state==AudioTrack.STATE_INITIALIZED)
            check(audio.setVolume(gain)==AudioTrack.SUCCESS)
            audio.play();track=audio
        }catch(e:Exception){audio.release();throw e}
    }
    private val tick:Runnable=object:Runnable{
        override fun run(){
            if(!enabled || closed)return
            val up=SystemClock.uptimeMillis();val now=SystemClock.elapsedRealtime()
            if (selective) {
                try {
                    playSelective(now)
                } catch (e: Exception) {
                    android.util.Log.e("ThirdEyeAudio", "Selective playback failed", e)
                    stop(R.string.hrtf_error)
                    return
                }
                main.postDelayed(this, 10)
                return
            }
            val position=RadarScanPolicy.position(origin,up) ?: return
            if(position.cycle!=cycle){
                cycle=position.cycle;slot=-1;played=0
                plan=RadarScanPolicy.plan(points,now,limit)
            }
            // At most the currently due slot; missed slots are not caught up.
            if(position.slot!=slot){
                slot=position.slot
                val value=RadarScanPolicy.current(plan,points,position,now)
                if(value!=null){
                    val index=bank!!.nearest(value.point.azimuthDegrees,value.point.elevationDegrees)
                    val samples = cache[Sound(index)]
                    if(samples!=null){
                        try{play(samples,DistanceBeepPolicy.signal(value.point.rangeMm,null,0)!!.gain);played++}
                        catch(e:Exception){android.util.Log.e("ThirdEyeAudio","Radar playback failed",e);stop(R.string.hrtf_error);return}
                    }
                }
            }
            if(announced!=cycle || played!=lastPlayed || slot==15){
                status(if(plan.isEmpty())R.string.radar_waiting else R.string.radar_active,plan.size,played)
                announced=cycle;lastPlayed=played
            }
            main.postAtTime(this,RadarScanPolicy.nextBoundary(origin,SystemClock.uptimeMillis()))
        }
    }
    private fun playSelective(now: Long) {
        if (warningMuted) return
        val urgent = warning
        if (urgent != null) {
            if (now > urgent.validUntil) {
                warning = null
            } else {
                cache[urgent.sound]?.let { samples ->
                    play(samples, 1f)
                    warningEndsAt = SystemClock.elapsedRealtime() + durationMs(samples)
                    warning = null
                }
                return
            }
        }
        if (now < warningEndsAt) return
        val fresh = regions.filter { it.validUntil >= now }
        if (playingRegion != null && fresh.none { it.id == playingRegion }) silence()
        val next = schedule.next(fresh, now) { directions[it.id] in cache }
        if (next != null) {
            val samples = cache.getValue(directions.getValue(next.id))
            play(samples, SweepVolume.gain(next.rangeMm))
            playingRegion = next.id
            schedule.played(SystemClock.elapsedRealtime(), durationMs(samples) + 50)
            played++
        }
        val code = if (fresh.isEmpty()) R.string.radar_waiting else R.string.selective_active
        if (fresh.size != slot || played != lastPlayed) {
            status(code, fresh.size, played)
            slot = fresh.size
            lastPlayed = played
        }
    }
    private fun durationMs(samples: ShortArray) = (samples.size / 2 * 1000L + 44099) / 44100

    fun stop(code:Int=R.string.radar_stopped){
        enabled=false;token++;main.removeCallbacks(tick);requested.clear();invalidate()
        runCatching{track?.release()};track=null
        manager.abandonAudioFocusRequest(focus)
        if(!closed)status(code,0,0)
    }
    fun close(){stop();closed=true;cache.clear();worker.shutdown();main.removeCallbacksAndMessages(null)}
}
