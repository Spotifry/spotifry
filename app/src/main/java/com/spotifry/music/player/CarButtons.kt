package com.spotifry.music.player

import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import com.spotifry.music.data.DownloadState

/**
 * The buttons beside play and next in the car: shuffle, repeat and save. Android keeps one list for every place that
 * shows the player, so the phone's own media controls can show them too. [save] null: nothing to save (a radio station,
 * a file already on the phone).
 */
@UnstableApi
fun carButtons(shuffle: Boolean, repeat: Int, save: DownloadState?): List<CommandButton> = listOfNotNull(
    CommandButton.Builder(if (shuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
        .setPlayerCommand(Player.COMMAND_SET_SHUFFLE_MODE, !shuffle)
        .setDisplayName(if (shuffle) "Turn shuffle off" else "Shuffle").build(),
    when (repeat) {
        Player.REPEAT_MODE_OFF -> Triple(CommandButton.ICON_REPEAT_OFF, Player.REPEAT_MODE_ALL, "Repeat all")
        Player.REPEAT_MODE_ALL -> Triple(CommandButton.ICON_REPEAT_ALL, Player.REPEAT_MODE_ONE, "Repeat this song")
        else -> Triple(CommandButton.ICON_REPEAT_ONE, Player.REPEAT_MODE_OFF, "Turn repeat off")
    }.let { (icon, next, name) -> CommandButton.Builder(icon).setPlayerCommand(Player.COMMAND_SET_REPEAT_MODE, next).setDisplayName(name).build() },
    when (save) {
        null -> null
        DownloadState.Saved -> CommandButton.ICON_CHECK_CIRCLE_FILLED to "Saved on this phone"
        DownloadState.Waiting, is DownloadState.Downloading -> CommandButton.ICON_SYNC to "Saving"
        DownloadState.Idle, is DownloadState.Failed -> CommandButton.ICON_PLUS_CIRCLE_UNFILLED to "Save on this phone"
    }?.let { (icon, name) -> CommandButton.Builder(icon).setSessionCommand(SessionCommand(PlaybackService.SAVE_SONG, Bundle.EMPTY)).setDisplayName(name).build() },
)
