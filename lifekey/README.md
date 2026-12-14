# LAAP LifeKey Genesis v0.1

Experimental portable CLI, single writable vault. Python reference implementation chosen to validate the USB workflow before a Rust port. Requires Python 3.10+ and dependencies on each host. No autorun, privilege escalation, remote shell, robot actuation, or model calls.

## Quickstart
From this directory:
```sh
python -m pip install .
laap --vault /path/to/usb/LAAP init --name Aris
laap --vault /path/to/usb/LAAP remember
laap --vault /path/to/usb/LAAP sleep
laap --vault /path/to/usb/LAAP awaken
laap --vault /path/to/usb/LAAP recall
python -m unittest -v
```
Use the actual USB path on each host. Safely eject after commands finish. Do not commit vault files. Back up the encrypted vault separately and retain the passphrase. Use trusted hosts only: unlocked memory and keys are accessible to a compromised host.

## Integration boundaries
LAAPer owns personal identity and memory. Existing Kotlin MemoryStore/ProfileStore and RelayGateway need an explicit consent-based adapter. LAAP-AGI/NEXUS owns cognition; model gateway integration pending. Hardware SDK owns device execution and safety interlocks. Ecosystem Contract Fabric v0.2 governs wire compatibility. The local signed frame format here is experimental and NOT a canonical CSF wire implementation. No cross-device live synchronization yet.

## Limitations
Scrypt + Fernet encrypted snapshot, Ed25519 signed linear event chain, local file lock and atomic replacement. Whole history is rewritten on each commit. File lock does not coordinate copied vaults. No rollback detection against an older valid snapshot, no hardware-backed key, no distributed lease, no recovery key, no deletion workflow, no guaranteed power-loss durability on removable media. Do not use for irreplaceable data yet. Next: contract conformance, encrypted incremental ledger, model gateway, signed portable binaries, authenticated device pairing and scoped capability broker.
