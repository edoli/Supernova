# Porter source import

This tree contains the subset of [Porter](https://github.com/d4rken-org/porter/tree/cfc85f51822ac6a1709ecafa223855ac0ca28a23) used by Supernova Agent. Porter was pinned at cfc85f51822ac6a1709ecafa223855ac0ca28a23 with porter-api at 309e12a1fb0ed38a85c1e5204f3de8fb338fc583. The APK ships the original [license, notice and MIT attribution](../../agent/src/main/assets/porter/).

* The manager's ADB transport, pairing JNI and mDNS files retain upstream paths. Pairing uses bundled Conscrypt. The app accepts only local TLS connections. No generic ADB interface is exported.
* The starter executable and PorterServer are reduced forks. They retain the UID 2000 launch path and manager Binder delivery. The manager process owns the session and losing it ends the server. The private AIDL interface includes display lifecycle, launcher-entry preview and shared storage operations. It has no third-party clients or Porter SDK compatibility.
* File calls check the manager UID and use the Agent module's shared disk implementation. The server resolves relative paths under shared storage, compares the reviewed plan before an edit and polls the manager for cancellation during long operations. Recheck the file probes in [the Agent guide](../../docs/agent.md#storage) after updating Porter.
* The private session also handles phone management and one-shot Android shell calls. The Agent requires a foreground command review and a separate output review. The server checks the manager UID, polls for cancellation and bounds output and runtime. There is no external command endpoint.
* No stock manager UI, artwork, documentation, shell frontend, permission grants, inbound network listener or root support is included.

For updates, diff the upstream paths against the pinned commit. Review the starter and server separately, then retest delivery, denial of other callers, pairing, display teardown, manual stop and recovery before updating the pin. Do not replace this directory wholesale with the full upstream checkout.
