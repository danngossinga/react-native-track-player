//
//  Metadata.swift
//  RNTrackPlayer
//
//  Created by David Chavez on 23.06.19.
//  Copyright © 2019 David Chavez. All rights reserved.
//

import Foundation
import MediaPlayer
import SwiftAudioEx

struct Metadata {
    private static var currentImageTask: URLSessionDataTask?
    // The last artwork downloaded, by address. Now Playing is updated many times per song (each
    // state change, each second while playing): each update used to download the artwork again
    // (time to sound, 2026-12-07). A failed download is not kept, so the next update retries,
    // like Android. Guarded by `artworkLock`: callers run on the main and the module queues, and
    // downloads finish on URLSession's queue.
    private static let artworkLock = NSLock()
    private static var cachedArtworkURL: URL?
    private static var cachedArtwork: MPMediaItemArtwork?
    // The address being downloaded: an update for the same address lets that download finish
    // instead of restarting it (like Android), so a slow cover still arrives. Under `artworkLock`.
    private static var loadingArtworkURL: URL?

    static func update(for player: AudioPlayer, with metadata: [String: Any]) {
        let wantedURL = MediaURL(object: metadata["artwork"])?.value
        artworkLock.lock()
        let keepsLoad = wantedURL != nil && wantedURL == loadingArtworkURL
        if !keepsLoad {
            currentImageTask?.cancel()
            loadingArtworkURL = nil
        }
        artworkLock.unlock()
        var ret: [NowPlayingInfoKeyValue] = []
        
        if let title = metadata["title"] as? String {
            ret.append(MediaItemProperty.title(title))
        }
        
        if let artist = metadata["artist"] as? String {
            ret.append(MediaItemProperty.artist(artist))
        }
        
        if let album = metadata["album"] as? String {
            ret.append(MediaItemProperty.albumTitle(album))
        }
        
        if let duration = metadata["duration"] as? Double {
            ret.append(MediaItemProperty.duration(duration))
        }
        
        if let elapsedTime = metadata["elapsedTime"] as? Double {
            ret.append(NowPlayingInfoProperty.elapsedPlaybackTime(elapsedTime))
        }

        if let isLiveStream = metadata["isLiveStream"] as? Bool {
            ret.append(NowPlayingInfoProperty.isLiveStream(isLiveStream))
        }
        
        player.nowPlayingInfoController.set(keyValues: ret)
        
        if let artworkURL = MediaURL(object: metadata["artwork"]) {
            let url = artworkURL.value
            artworkLock.lock()
            let cached = cachedArtworkURL == url ? cachedArtwork : nil
            artworkLock.unlock()
            if let cached {
                player.nowPlayingInfoController.set(keyValue: MediaItemProperty.artwork(cached))
                return
            }
            if keepsLoad { return }
            // Another song's cover must not stay while this one loads (Android shows none either).
            player.nowPlayingInfoController.set(keyValue: MediaItemProperty.artwork(nil))
            let task = URLSession.shared.dataTask(with: url, completionHandler: { [weak player] (data, _, error) in
                artworkLock.lock()
                // A download for an address no longer wanted (cancelled late) shows nothing.
                let stillWanted = loadingArtworkURL == url
                if stillWanted { loadingArtworkURL = nil }
                var artwork: MPMediaItemArtwork?
                if stillWanted, let data = data, let image = UIImage(data: data), error == nil {
                    artwork = MPMediaItemArtwork(boundsSize: image.size, requestHandler: { (size) -> UIImage in
                        return image
                    })
                    cachedArtworkURL = url
                    cachedArtwork = artwork
                }
                artworkLock.unlock()
                if let artwork {
                    player?.nowPlayingInfoController.set(keyValue: MediaItemProperty.artwork(artwork))
                }
            })
            artworkLock.lock()
            loadingArtworkURL = url
            currentImageTask = task
            artworkLock.unlock()
            task.resume()
        } else {
            player.nowPlayingInfoController.set(keyValue: MediaItemProperty.artwork(nil))
        }
    }
}
