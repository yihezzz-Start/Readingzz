package com.localcomic.reader

import android.app.Application
import com.localcomic.reader.data.BookRepository
import com.localcomic.reader.data.GroupRepository
import com.localcomic.reader.data.IconSwitcher

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        BookRepository.init(this)
        GroupRepository.init(this)
        IconSwitcher.ensureApplied(this)
    }
}
