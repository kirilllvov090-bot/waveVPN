package com.wavevpn.app.di

import android.content.Context
import androidx.room.Room
import com.example.BuildConfig
import com.wavevpn.app.data.local.ServerDao
import com.wavevpn.app.data.local.SubscriptionDao
import com.wavevpn.app.data.local.WaveDatabase
import com.wavevpn.app.domain.parser.SubscriptionParser
import com.wavevpn.app.domain.usecase.AutoSelectServerUseCase
import com.wavevpn.app.domain.usecase.GeoCountryResolver
import com.wavevpn.app.domain.usecase.ServerPinger
import com.wavevpn.app.vpn.IpGeoVerifier
import com.wavevpn.app.vpn.RealDelayPinger
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object WaveVpnModule {

    @Provides
    @Singleton
    fun provideWaveDatabase(@ApplicationContext context: Context): WaveDatabase =
        Room.databaseBuilder(context, WaveDatabase::class.java, "wave_vpn.db")
            .addMigrations(WaveDatabase.MIGRATION_1_2, WaveDatabase.MIGRATION_2_3)
            .fallbackToDestructiveMigration(dropAllTables = true)
            .build()

    @Provides
    fun provideSubscriptionDao(db: WaveDatabase): SubscriptionDao = db.subscriptionDao()

    @Provides
    fun provideServerDao(db: WaveDatabase): ServerDao = db.serverDao()

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        if (BuildConfig.DEBUG) {
            builder.addInterceptor(
                HttpLoggingInterceptor().apply {
                    level = HttpLoggingInterceptor.Level.BASIC
                }
            )
        }
        return builder.build()
    }

    @Provides
    @Singleton
    fun provideSubscriptionParser(): SubscriptionParser = SubscriptionParser()

    @Provides
    @Singleton
    fun provideServerPinger(realDelayPinger: RealDelayPinger): ServerPinger = realDelayPinger

    @Provides
    @Singleton
    fun provideGeoCountryResolver(ipGeoVerifier: IpGeoVerifier): GeoCountryResolver = ipGeoVerifier

    @Provides
    @Singleton
    fun provideAutoSelectServerUseCase(
        pinger: ServerPinger,
        geoCountryResolver: GeoCountryResolver
    ): AutoSelectServerUseCase =
        AutoSelectServerUseCase(
            pinger = pinger,
            geoCountryResolver = geoCountryResolver,
            maxConcurrency = 8,
            verifyConcurrency = 4
        )
}
