package com.nezhahq.agent.executor

import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall
import io.grpc.ForwardingClientCallListener.SimpleForwardingClientCallListener
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import proto.Nezha.IOStreamData
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub

internal fun fileManagerRpc(stub: NezhaServiceCoroutineStub, requests: Flow<IOStreamData>): Flow<IOStreamData> = flow {
    coroutineScope {
        // grpc-kotlin closes its response channel on transport termination. The collector may
        // already be inside a blocking file read and unable to observe the closed channel.
        val onCallClosed = object : ClientInterceptor {
            override fun <ReqT, RespT> interceptCall(
                method: MethodDescriptor<ReqT, RespT>, callOptions: CallOptions, next: Channel
            ): ClientCall<ReqT, RespT> = object : SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
                override fun start(listener: Listener<RespT>, headers: Metadata) {
                    super.start(object : SimpleForwardingClientCallListener<RespT>(listener) {
                        override fun onClose(status: Status, trailers: Metadata) {
                            super.onClose(status, trailers)
                            this@coroutineScope.cancel("File IOStream closed (${status.code})")
                        }
                    }, headers)
                }
            }
        }
        stub.withInterceptors(onCallClosed).iOStream(requests).collect { emit(it) }
    }
}
