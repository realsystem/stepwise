package app.stepwise.di

import android.content.Context
import app.stepwise.data.AppClock
import app.stepwise.data.SystemAppClock
import app.stepwise.data.db.StepwiseDatabase
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): StepwiseDatabase = StepwiseDatabase.build(context)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class ClockModule {
    @Binds
    abstract fun clock(impl: SystemAppClock): AppClock
}
