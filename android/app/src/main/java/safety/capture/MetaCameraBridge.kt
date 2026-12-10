package safety.capture

import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.camera.types.StreamState
import java.util.UUID

/** Uses pinned SDK1.0.1 types. Artifact metadata must be prepared separately; stream state alone is not a sample. */
object MetaCameraBridge {
    fun softwareFixture(id: UUID, permission: PermissionStatus, stream: StreamState,
                        artifact: MediaArtifact?, clock: CaptureClock): CaptureRecord {
        require(permission == PermissionStatus.Granted || permission == PermissionStatus.Denied) {
            "Unsupported SDK permission state"
        }
        if (permission == PermissionStatus.Denied)
            return CaptureRecord.mediaFixture(id,MediaKind.VIDEO,false,null,CaptureClock.Unknown)
        if (stream == StreamState.CLOSED || stream == StreamState.STOPPED)
            return CaptureRecord.mediaFixture(id,MediaKind.VIDEO,true,null,CaptureClock.Unknown,CaptureFailure.DISCONNECTED)
        return CaptureRecord.mediaFixture(id,MediaKind.VIDEO,true,
            if (stream == StreamState.STREAMING) artifact else null,clock)
    }
}
