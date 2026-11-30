# Instrumentation is a separately compiled APK. AGP applies the target mapping to it, but cannot
# reconstruct shared methods/constructors whose signatures target-only optimization has removed.
# Preserve the shared library ABI only in r1test. Renaming is still allowed and mapped in the tests;
# private implementation code and the app_process helper implementation remain optimizable.
# These are NOT release/consumer rules. Never include this file in the release build type.
-keep,allowobfuscation class kotlin.** { public *; protected *; }
-keep,allowobfuscation class kotlinx.coroutines.** { public *; protected *; }
# Compose UI test and ActivityScenario call these platform/UI APIs across the APKs. DataStore and
# other AndroidX implementation packages are not blanket-kept; production callers own those paths.
-keep,allowobfuscation class androidx.compose.** { public *; protected *; }
-keep,allowobfuscation class androidx.lifecycle.** { public *; protected *; }
-keep,allowobfuscation class androidx.activity.** { public *; protected *; }
-keep,allowobfuscation class androidx.savedstate.** { public *; protected *; }
-keep,allowobfuscation class androidx.core.** { public *; protected *; }
-keep,allowobfuscation class androidx.collection.** { public *; protected *; }
-keep,allowobfuscation class androidx.arch.core.** { public *; protected *; }
# Runner and Espresso/ActivityScenario reference these shared types from the separate test APK.
-keep,allowobfuscation class androidx.tracing.** { public *; protected *; }
-keep,allowobfuscation class androidx.concurrent.futures.** { public *; protected *; }
-keep,allowobfuscation interface com.google.common.util.concurrent.ListenableFuture { public *; }
# Only the device migration seeder creates a legacy MasterKey/EncryptedSharedPreferences instance.
-keep,allowobfuscation class androidx.security.crypto.** { public *; protected *; }

# Explicit application ABI used by the immutable test application graph and device assertions.
# Service classes and MainViewModel already have production keep rules.
-keep,allowobfuscation class com.nezhahq.agent.NezhaAgentApplication { public *; protected *; }
-keep,allowobfuscation class com.nezhahq.agent.AppContainer { public *; }
-keep,allowobfuscation class com.nezhahq.agent.MainViewModel$Companion { public *; }
-keep,allowobfuscation class com.nezhahq.agent.NekogramLiquidGlassBarView
-keep,allowobfuscation class com.nezhahq.agent.grpc.ConnectionStateHolder { public *; }
-keep,allowobfuscation class com.nezhahq.agent.grpc.ManagedGrpcConnection { public *; }
-keep,allowobfuscation class com.nezhahq.agent.core.config.ConfigRepository** { public *; }
-keep,allowobfuscation class com.nezhahq.agent.core.config.StorageStatus { public *; }
-keep,allowobfuscation class com.nezhahq.agent.core.model.AgentConfig { public *; }
-keep,allowobfuscation class com.nezhahq.agent.core.model.ConnectionDraft { public *; }
-keep,allowobfuscation class com.nezhahq.agent.core.model.AutoStartState { public *; }
-keep,allowobfuscation class com.nezhahq.agent.core.model.KeepAliveSettings { public *; }
-keep,allowobfuscation class com.nezhahq.agent.core.model.RemoteCapabilities { public *; }
-keep,allowobfuscation class com.nezhahq.agent.core.model.RemoteCapability { public *; }
-keep,allowobfuscation class com.nezhahq.agent.core.model.SimulatorDraft { public *; }
-keep,allowobfuscation class com.nezhahq.agent.core.security.RootModeMutationCoordinator { public *; }

-keep,allowobfuscation class com.nezhahq.agent.util.AndroidConfigurationKeyProvider { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.AndroidLegacyConfigurationOperations { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.ConfigurationPersistence { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.ConfigurationStorageCoordinator { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.ConfigurationValues { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.StoredConfiguration { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.PublishedConfiguration { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.EncryptedConfigurationDataStore { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.LegacyConfigurationOperations { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.LegacyPlaintextConfiguration { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.FileManager { public *; }
-keep,allowobfuscation interface com.nezhahq.agent.executor.PrivilegedFileShell { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.PrivilegedFileShell$DefaultImpls { public *; }
-keep,allowobfuscation interface com.nezhahq.agent.executor.DownloadFileSource { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.DownloadFileSource$DefaultImpls { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.ShellDownloadSource { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.CommandInputStream { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.CommandInputStreamKt { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.UploadTargetWriter { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.UploadTargetWriterKt { public *; }
-keep,allowobfuscation interface com.nezhahq.agent.executor.TerminalShell { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.ProcessTerminalShell { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.TerminalPrivilege { public *; }
-keep,allowobfuscation interface com.nezhahq.agent.executor.TerminalProcessExitProof { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.TerminalShellKt { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.TerminalSessionOwner { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.TerminalShutdownPendingException { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.LegacyProcessMainKt { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.TerminalIdentity { public *; }
-keep,allowobfuscation class com.nezhahq.agent.executor.TerminalProtocolKt { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.ShellBackendPolicy { public *; }
# Exact cross-APK ABI used by the file and runtime cancellation regressions.
-keep,allowobfuscation class com.nezhahq.agent.executor.TaskExecutor {
    public static ** INSTANCE;
    public *** executeTask*(...);
}
-keep,allowobfuscation class com.nezhahq.agent.util.IsolatedShellCommandKt { public *; }
-keep,allowobfuscation class com.nezhahq.agent.util.ShellCommandResult { public *; }
-keep,allowobfuscation interface com.nezhahq.agent.grpc.GrpcConnection { public *; }
-keep,allowobfuscation enum com.nezhahq.agent.grpc.GrpcTransportMode { *; }
# Exact constructor used to inject controlled DNS into the real runtime cancellation regression.
-keep,allowobfuscation class com.nezhahq.agent.util.TcpConnector { public <init>(...); }
# Cross-APK calls from the blocked GPU handshake, stop and UI sampling regression.
-keep,allowobfuscation class com.nezhahq.agent.collector.GpuHardwareInfoCache {
    public <init>(kotlin.jvm.functions.Function0,kotlin.jvm.functions.Function0,long,int,kotlin.jvm.internal.DefaultConstructorMarker);
    public kotlin.Pair getCachedInfo();
    public java.lang.Object awaitName(kotlin.coroutines.Continuation);
}
-keep,allowobfuscation class com.nezhahq.agent.collector.GpuCollector {
    public <init>(kotlin.jvm.functions.Function0,long,com.nezhahq.agent.collector.GpuHardwareInfoCache,int,kotlin.jvm.internal.DefaultConstructorMarker);
}
-keep,allowobfuscation class com.nezhahq.agent.ui.main.AndroidInstantSampler {
    public <init>(android.content.Context,com.nezhahq.agent.collector.GpuHardwareInfoCache);
    public java.lang.Object sample(kotlin.coroutines.Continuation);
}

-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.ApplicationHelperLauncher { public *; }
# Wire types used directly by the optimized helper and scoped shell-UID device regressions.
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperProtocol {
    public static ** INSTANCE;
    public byte[] nonce();
    public java.lang.String nonceArgument(byte[]);
    public ** decodeHello(byte[]);
    public byte[] encodeRequest(...);
}
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperProtocol$Reader {
    public <init>(java.io.InputStream);
    public ** header(java.util.Set);
    public byte[] payload(...);
}
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperProtocol$Writer {
    public <init>(java.io.OutputStream);
    public void frame(...);
}
-keep,allowobfuscation enum com.nezhahq.agent.mcp.transport.HelperProtocol$Kind { public static ** *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperProtocol$Request { public <init>(...); }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperProtocol$Header { public ** getKind(); }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperProtocol$Hello {
    public boolean verified(...);
    public static boolean verified$default(...);
    public long getStartTimeTicks();
}
-keep,allowobfuscation interface com.nezhahq.agent.mcp.transport.HelperProcessLease { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperProcessLease$DefaultImpls { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.ScopedReadProtocol {
    public static ** INSTANCE;
    public byte[] encode(...);
    public java.lang.String error(byte);
}
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.ScopedReadProtocol$Binding { public <init>(...); }
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol {
    public static ** INSTANCE;
    public byte[] encode(...);
    public ** failure(...);
    public byte[] encodePin(...);
}
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol$Open { public <init>(...); }
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol$Stage { public <init>(...); }
-keep,allowobfuscation enum com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol$Operation { public static ** *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.WorkspaceRootSender { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceMutationPin { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.PrivilegedWorkspaceMutations {
    public <init>(...);
    public ** upload(...);
    public ** delete(...);
}
-keep,allowobfuscation interface com.nezhahq.agent.mcp.transport.HelperLauncher { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceRootPin {
    public java.lang.String getPath();
    public long getDevice();
    public long getInode();
    public long getMountId();
    public android.os.ParcelFileDescriptor duplicateDescriptor();
    public void verifyLocation();
    public void close();
}
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceTransferredRoot {
    public static ** Companion;
    public void close();
}
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceTransferredRoot$Companion { public ** take(...); }
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceFiles$Companion { public int deletePinned(...); }
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceMutationPin {
    public ** getRoot();
    public long getTargetDevice();
    public long getTargetInode();
    public int getTargetUid();
    public void close();
}
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceFiles { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceDownload { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceUpload { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceReceipt { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceFailure { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.McpHelperTransport { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperLifecycleOwner { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperDeadline { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperDeadline$Companion { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperCall { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperLaunchSpec { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperExchangeResult** { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.OwnedMcpResult { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperBackend { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transport.HelperFailure { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transfer.TransferSession { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.transfer.TransferTimeouts { public <init>(...); }
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.R2WorkspaceAccess { public <init>(...); }
-keep,allowobfuscation class com.nezhahq.agent.mcp.workspace.WorkspaceFiles { public <init>(...); }
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.PrivilegedGateway** { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.PrivilegedService { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.PrivilegedHelperAuthority { public *; }
-keep,allowobfuscation class com.nezhahq.agent.mcp.privileged.PrivilegedHelperAuthority$Permit { public *; }

# Exact immutable state getters used by AndroidLifecycleRegressionTest.
-keep,allowobfuscation class com.nezhahq.agent.ui.main.MainUiState {
    public com.nezhahq.agent.ui.main.UiConfigurationState getConfiguration();
    public com.nezhahq.agent.ui.main.RunControlState getRun();
}
-keep,allowobfuscation class com.nezhahq.agent.ui.main.RunControlState {
    public com.nezhahq.agent.service.AgentStopState getStop();
}
-keep,allowobfuscation class com.nezhahq.agent.service.AgentStopState {
    public com.nezhahq.agent.service.AgentStopPhase getPhase();
    public boolean getBlocksStart();
}
-keep,allowobfuscation enum com.nezhahq.agent.service.AgentStopPhase { *; }
-keep,allowobfuscation class com.nezhahq.agent.ui.main.UiConfigurationState {
    public boolean getLoading();
    public com.nezhahq.agent.ui.main.ConnectionFields getConnection();
}
-keep,allowobfuscation class com.nezhahq.agent.ui.main.ConnectionFields {
    public java.lang.String getServer();
    public java.lang.String getSecret();
}

# Only the controlled r1test Activity's cross-APK test methods; release has no such Activity.
-keep,allowobfuscation class com.nezhahq.agent.device.NotificationPermissionTestActivity {
    public <init>();
    public void setPendingRequest(java.lang.Long);
    public int launchCount();
    public int launchedRequestCode(int);
    public long[] deliveredRequestIds();
    public boolean[] deliveredGrants();
    public androidx.activity.result.ActivityResultRegistry registryInstanceForTest();
    public boolean dispatchPermissionResult(int, boolean);
}
