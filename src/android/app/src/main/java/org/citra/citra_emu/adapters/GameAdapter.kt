// Copyright 2023-2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.adapters

import android.content.SharedPreferences
import android.os.SystemClock
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.findNavController
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.AsyncDifferConfig
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.citra.citra_emu.CitraApplication
import org.citra.citra_emu.HomeNavigationDirections
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.R
import org.citra.citra_emu.adapters.GameAdapter.GameViewHolder
import org.citra.citra_emu.databinding.CardGameBinding
import org.citra.citra_emu.fragments.AboutGameBottomSheet
import org.citra.citra_emu.model.Game
import org.citra.citra_emu.utils.BuildUtil
import org.citra.citra_emu.utils.FileUtil
import org.citra.citra_emu.utils.GameIconUtils
import org.citra.citra_emu.utils.Log
import org.citra.citra_emu.utils.ShortcutHelper
import org.citra.citra_emu.viewmodel.GamesViewModel

class GameAdapter(
    private val activity: AppCompatActivity,
    private val inflater: LayoutInflater,
    private val openImageLauncher: ActivityResultLauncher<String>?,
    private val onRequestCompressOrDecompress: (
        (inputPath: String, suggestedName: String, shouldCompress: Boolean) -> Unit
    )? = null
) : ListAdapter<Game, GameViewHolder>(AsyncDifferConfig.Builder(DiffCallback()).build()),
    View.OnClickListener,
    View.OnLongClickListener {
    private var lastClickTime = 0L

    private val preferences: SharedPreferences
        get() = PreferenceManager.getDefaultSharedPreferences(CitraApplication.appContext)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GameViewHolder {
        // Create a new view.
        val binding = CardGameBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        binding.cardGame.setOnClickListener(this)
        binding.cardGame.setOnLongClickListener(this)

        // Use that view to create a ViewHolder.
        return GameViewHolder(binding)
    }

    override fun onBindViewHolder(holder: GameViewHolder, position: Int) {
        holder.bind(currentList[position])
    }

    override fun getItemCount(): Int = currentList.size

    /**
     * Launches the game that was clicked on.
     *
     * @param view The card representing the game the user wants to play.
     */
    override fun onClick(view: View) {
        // Double-click prevention, using threshold of 1000 ms
        if (SystemClock.elapsedRealtime() - lastClickTime < 1000) {
            return
        }
        lastClickTime = SystemClock.elapsedRealtime()

        val holder = view.tag as GameViewHolder
        if (!gameExists(holder)) return

        val preferences =
            PreferenceManager.getDefaultSharedPreferences(CitraApplication.appContext)
        preferences.edit()
            .putLong(
                holder.game.keyLastPlayedTime,
                System.currentTimeMillis()
            )
            .apply()

        val action = HomeNavigationDirections.actionGlobalEmulationActivity(holder.game)
        view.findNavController().navigate(action)

        // 后台刷新动态快捷方式的排序（最近游玩已写入）
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val games = ViewModelProvider(activity)[GamesViewModel::class.java].games.value
                ShortcutHelper.updateDynamicShortcuts(view.context.applicationContext, games)
            } catch (_: Exception) { }
        }
    }

    /**
     * Opens the about game dialog for the game that was clicked on.
     *
     * @param view The view representing the game the user wants to play.
     */
    override fun onLongClick(view: View): Boolean {
        val context = view.context
        val holder = view.tag as GameViewHolder
        if (!gameExists(holder)) return true

        if (!holder.game.valid) {
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.properties)
                .setMessage(R.string.properties_not_loaded)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        } else {
            // AboutGameBottomSheet (DialogFragment) survives configuration changes and
            // supports picking a custom shortcut icon
            AboutGameBottomSheet.newInstance(holder.game)
                .show(activity.supportFragmentManager, AboutGameBottomSheet.TAG)
        }
        return true
    }

    // Triggers a library refresh if the user clicks on stale data
    private fun gameExists(holder: GameViewHolder): Boolean {
        if (holder.game.isInstalled) {
            return true
        }
        val path = holder.game.path
        val pathUri = path.toUri()
        var gameExists: Boolean
        if (BuildUtil.isGooglePlayBuild || FileUtil.isNativePath(path)) {
            gameExists =
                DocumentFile.fromSingleUri(
                    CitraApplication.appContext,
                    pathUri
                )?.exists() == true
        } else {
            val nativePath = NativeLibrary.getNativePath(pathUri)
            gameExists = NativeLibrary.nativeFileExists(nativePath)
        }
        return if (!gameExists) {
            Log.error("[GameAdapter] ROM file does not exist: $path")
            Toast.makeText(
                CitraApplication.appContext,
                R.string.loader_error_file_not_found,
                Toast.LENGTH_LONG
            ).show()

            ViewModelProvider(activity)[GamesViewModel::class.java].reloadGames(true)
            false
        } else {
            true
        }
    }

    inner class GameViewHolder(val binding: CardGameBinding) :
        RecyclerView.ViewHolder(binding.root) {
        lateinit var game: Game

        init {
            binding.cardGame.tag = this
        }

        fun bind(game: Game) {
            this.game = game

            binding.imageGameScreen.scaleType = ImageView.ScaleType.CENTER_CROP
            GameIconUtils.loadGameIcon(activity, game, binding.imageGameScreen)

            binding.textCompany.visibility = if (game.company.isEmpty()) {
                View.GONE
            } else {
                View.VISIBLE
            }
            binding.textGameRegion.visibility = if (game.regions.isEmpty()) {
                View.GONE
            } else {
                View.VISIBLE
            }

            binding.textGameTitle.text = if (game.fileType == "unknown") {
                CitraApplication.appContext.getString(R.string.invalid_rom)
            } else {
                game.title
            }
            binding.textCompany.text = game.company
            binding.textGameRegion.text = translateRegions(game.regions)
            binding.imageCartridge.visibility =
                if (preferences.getString("insertedCartridge", "") != game.path) {
                    View.GONE
                } else {
                    View.VISIBLE
                }

            binding.cardContents.setBackgroundColor(
                MaterialColors.getColor(
                    binding.cardContents,
                    R.attr.colorSurface
                )
            )

            binding.textGameTitle.postDelayed(
                {
                    binding.textGameTitle.ellipsize = TextUtils.TruncateAt.MARQUEE
                    binding.textGameTitle.isSelected = true

                    binding.textCompany.ellipsize = TextUtils.TruncateAt.MARQUEE
                    binding.textCompany.isSelected = true

                    binding.textGameRegion.ellipsize = TextUtils.TruncateAt.MARQUEE
                    binding.textGameRegion.isSelected = true
                },
                3000
            )
        }
    }

    private class DiffCallback : DiffUtil.ItemCallback<Game>() {
        override fun areItemsTheSame(oldItem: Game, newItem: Game): Boolean {
            // The title is taken into account to support 3DSX, which all have the titleID 0.
            // This only works now because we always return the English title, adjust if that changes.
            return oldItem.titleId == newItem.titleId && oldItem.title == newItem.title
        }

        override fun areContentsTheSame(oldItem: Game, newItem: Game): Boolean = oldItem == newItem
    }

    companion object {
        fun translateRegions(regionsString: String): String {
            val regions = regionsString.split("|")

            var final = ""

            regions.forEach {
                var res: Int = -1

                when (it) {
                    "Japan" -> res = R.string.japan

                    "North America" -> res = R.string.north_america

                    "Europe" -> res = R.string.europe

                    "Australia" -> res = R.string.australia

                    "China" -> res = R.string.china

                    "Korea" -> res = R.string.korea

                    "Taiwan" -> res = R.string.taiwan

                    "Region free" -> res = R.string.region_free

                    "Invalid region" -> res = R.string.invalid_region

                    "" -> res = R.string.invalid_region

                    else -> {
                        Log.error("[GameAdapter] Unrecognized region string \"$it\"")
                        res = R.string.region_get_error
                    }
                }

                final += CitraApplication.appContext.getString(res) + "|"
            }

            final = final
                .dropLast(1) // Remove trailing seperator
                .replace("|", ", ")

            return final
        }
    }
}
