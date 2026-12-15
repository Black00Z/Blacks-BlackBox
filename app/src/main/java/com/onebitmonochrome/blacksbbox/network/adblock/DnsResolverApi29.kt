package com.onebitmonochrome.blacksbbox.network.adblock

import android.net.DnsResolver
import android.net.Network
import android.os.CancellationSignal
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.concurrent.Executor

/** Keeps API 29 DNS resolver references out of the service's load path on older Android versions. */
@RequiresApi(Build.VERSION_CODES.Q)
internal object DnsResolverApi29 {
    interface Callback {
        fun onAnswer(answer: ByteArray, rcode: Int)
        fun onError()
    }

    fun rawQuery(
        network: Network,
        query: ByteArray,
        executor: Executor,
        cancellationSignal: CancellationSignal,
        callback: Callback
    ) {
        DnsResolver.getInstance().rawQuery(
            network,
            query,
            0,
            executor,
            cancellationSignal,
            object : DnsResolver.Callback<ByteArray> {
                override fun onAnswer(answer: ByteArray, rcode: Int) = callback.onAnswer(answer, rcode)

                override fun onError(error: DnsResolver.DnsException) = callback.onError()
            }
        )
    }
}
