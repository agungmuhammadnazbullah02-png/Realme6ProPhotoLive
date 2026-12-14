package com.livephoto.realme

import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.io.File

class ViewerActivity : AppCompatActivity() {
    private lateinit var grid: GridView
    private lateinit var imgFull: ImageView
    private lateinit var videoView: VideoView
    private var dirs: List<File> = emptyList()

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        setContentView(R.layout.activity_viewer)
        grid = findViewById(R.id.grid)
        imgFull = findViewById(R.id.imgFull)
        videoView = findViewById(R.id.videoView)
        val album = File(getExternalFilesDir(null), "LivePhoto")
        dirs = album.listFiles { f -> f.isDirectory && f.extension == "lplive" }?.sortedByDescending { it.name } ?: emptyList()
        if (dirs.isEmpty()) { Toast.makeText(this, "Belum ada Live Photo", Toast.LENGTH_SHORT).show(); finish(); return }
        grid.adapter = object : ArrayAdapter<File>(this, android.R.layout.simple_list_item_1, dirs) {
            override fun getView(pos: Int, v: View?, parent: android.view.ViewGroup): View {
                val iv = (v as? ImageView) ?: ImageView(context).apply { layoutParams = AbsListView.LayoutParams(360, 360); scaleType = ImageView.ScaleType.CENTER_CROP }
                BitmapFactory.decodeFile(File(dirs[pos], "photo.jpg").absolutePath)?.let { iv.setImageBitmap(it) }
                return iv
            }
        }
        grid.setOnItemClickListener { _, _, pos, _ -> showLivePhoto(dirs[pos]) }
        imgFull.setOnClickListener { hideViewer() }
        videoView.setOnClickListener { hideViewer() }
    }

    private fun showLivePhoto(dir: File) {
        val jpg = File(dir, "photo.jpg"); val mp4 = File(dir, "motion.mp4")
        imgFull.setImageBitmap(BitmapFactory.decodeFile(jpg.absolutePath))
        imgFull.visibility = View.VISIBLE
        if (mp4.exists()) {
            videoView.visibility = View.VISIBLE
            videoView.setVideoPath(mp4.absolutePath)
            videoView.setOnPreparedListener { it.isLooping = true; it.start() }
        }
    }

    private fun hideViewer() {
        videoView.stopPlayback(); videoView.visibility = View.GONE
        imgFull.visibility = View.GONE
    }

    override fun onDestroy() { super.onDestroy(); videoView.stopPlayback() }
}
