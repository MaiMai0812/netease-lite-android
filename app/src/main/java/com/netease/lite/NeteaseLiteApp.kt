package com.netease.lite

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.netease.lite.api.Client
import com.netease.lite.api.Http

/** Shared process-wide image loader; Coil requests reuse the app's OkHttp connection pool. */
class NeteaseLiteApp : Application(), ImageLoaderFactory {
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient(
                Client.http.newBuilder()
                    .addInterceptor { chain ->
                        val request = chain.request().newBuilder()
                            .header("User-Agent", Http.UA)
                            .header("Referer", Http.BASE + "/")
                            .build()
                        chain.proceed(request)
                    }
                    .build(),
            )
            .build()
}
