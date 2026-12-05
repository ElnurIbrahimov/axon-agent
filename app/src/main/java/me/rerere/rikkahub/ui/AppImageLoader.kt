package me.rerere.rikkahub.ui

import androidx.compose.runtime.Composable
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.setSingletonImageLoaderFactory
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import okhttp3.Call
import android.os.Build

/**
 * Coil setup extracted from RouteActivity.
 *
 * The single Coil ImageLoader configuration (OkHttp fetcher with HTTP cache-control,
 * animated/GIF decoding and SVG support with density scaling) used to live inline in the
 * activity's setContent lambda, mixing framework routing with image infrastructure. It is
 * application-wide configuration, so it now has one home; RouteActivity only calls it.
 */
@OptIn(ExperimentalCoilApi::class)
@Composable
internal fun ConfigureAppImageLoader(callFactory: Call.Factory) {
    setSingletonImageLoaderFactory { context ->
        ImageLoader.Builder(context)
            .crossfade(true)
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { callFactory },
                        cacheStrategy = { CacheControlCacheStrategy() },
                    ),
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    add(AnimatedImageDecoder.Factory())
                } else {
                    add(GifDecoder.Factory())
                }
                add(SvgDecoder.Factory(scaleToDensity = true))
            }
            .build()
    }
}
