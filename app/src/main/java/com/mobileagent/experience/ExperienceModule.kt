package com.mobileagent.experience

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Qualifier
import javax.inject.Singleton

/** 记忆目录（files/experience）。用限定符是为了不跟别的 File 依赖打架。 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ExperienceDir

/** 快捷路径目录（files/shortcuts，P2-12）。 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ShortcutsDir

@Module
@InstallIn(SingletonComponent::class)
object ExperienceModule {

    /**
     * 只有这一行碰 Android —— [ExperienceStore] 本身只认一个目录，
     * 于是它的全部边界逻辑都能在普通 JVM 单测里跑。
     */
    @Provides
    @Singleton
    @ExperienceDir
    fun provideExperienceDir(@ApplicationContext context: Context): File =
        File(context.filesDir, "experience")

    /** 快捷路径目录（files/shortcuts）：Agent 沉淀的「某 App 的固定步骤」都放这里。 */
    @Provides
    @Singleton
    @ShortcutsDir
    fun provideShortcutsDir(@ApplicationContext context: Context): File =
        File(context.filesDir, "shortcuts")
}
