package com.nuvio.tv.core.di

import com.nuvio.tv.core.tracking.TrackingHistoryWriter
import com.nuvio.tv.core.tracking.TrackingProvider
import com.nuvio.tv.data.yamtrack.YamtrackRepository
import com.nuvio.tv.data.yamtrack.YamtrackTrackingProvider
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

@Module
@InstallIn(SingletonComponent::class)
abstract class YamtrackModule {
    @Binds
    @IntoSet
    abstract fun bindYamtrackProvider(provider: YamtrackTrackingProvider): TrackingProvider

    companion object {
        @Provides
        @IntoSet
        fun provideYamtrackHistoryWriter(repository: YamtrackRepository): TrackingHistoryWriter = repository.writes
    }
}
