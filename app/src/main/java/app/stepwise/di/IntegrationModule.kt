package app.stepwise.di

import android.content.Context
import app.stepwise.BuildConfig
import app.stepwise.backup.BackupService
import app.stepwise.backup.BackupStoreFactory
import app.stepwise.calendar.CalendarApi
import app.stepwise.calendar.TokenProvider
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.google.GoogleAuthorizer
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {
    /** The only network clients in the app: Google Calendar and Google Drive, both optional and user-initiated. */
    @Provides
    @Singleton
    fun okHttp(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Provides
    @Singleton
    fun calendarApi(client: OkHttpClient) = CalendarApi(client)

    @Provides
    @Singleton
    fun backupService(repo: StepRepository, db: StepwiseDatabase, clock: AppClock) =
        BackupService(repo, db, clock, BuildConfig.VERSION_NAME)

    @Provides
    @Singleton
    fun storeFactory(@ApplicationContext context: Context, client: OkHttpClient, google: GoogleAuthorizer) =
        BackupStoreFactory(context, client, google)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AuthModule {
    @Binds
    abstract fun tokens(impl: GoogleAuthorizer): TokenProvider
}
