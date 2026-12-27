package com.ceres.android

import android.content.Context
import com.ceres.data.fund.FundRepository
import com.ceres.ui.data.FundHosts
import java.io.File


fun installFund(context: Context) {
    runCatching {
        val root = File(context.filesDir, "funddata").apply { mkdirs() }
        FundHosts.install(FundRepository(root))
    }
}
