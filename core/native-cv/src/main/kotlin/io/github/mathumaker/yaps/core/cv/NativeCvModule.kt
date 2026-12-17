/*
 * YAPS — Hilt Dependency Injection Module for :core:native-cv (Apache-2.0)
 */
package io.github.mathumaker.yaps.core.cv

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NativeCvModule {

    @Provides
    @Singleton
    fun provideDocumentBoxDetector(): DocumentBoxDetector = DocumentBoxDetector()

    @Provides
    @Singleton
    fun providePerspectiveWarpEngine(): PerspectiveWarpEngine = PerspectiveWarpEngine()

    @Provides
    @Singleton
    fun provideTextUnskewEngine(): TextUnskewEngine = TextUnskewEngine()

    @Provides
    @Singleton
    fun provideFingerRemovalEngine(): FingerRemovalEngine = FingerRemovalEngine()

    @Provides
    @Singleton
    fun provideDocumentFilterEngine(): DocumentFilterEngine = DocumentFilterEngine()

    @Provides
    @Singleton
    fun provideMrcCodecEngine(): MrcCodecEngine = MrcCodecEngine()
}
