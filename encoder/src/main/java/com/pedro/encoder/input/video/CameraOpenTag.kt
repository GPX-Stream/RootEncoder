package com.pedro.encoder.input.video

import com.pedro.common.base.CallbackTag

/**
 * GPX R82 — says which camera open a camera callback is for ([CallbackTag]).
 *
 * A caller wraps [Camera2ApiManager.openCameraId] in [withTag]. The manager reads the tag on the
 * calling thread and sets it around every [CameraCallbacks] call that open causes: the open's own
 * answer, its disconnect or error, the capture session's failure, and the abandon after the wait.
 * A callback for an earlier open, delivered after the next open began, still carries the earlier
 * open's tag. A reopen the manager starts itself (`reOpenCamera` from inside an open's callback)
 * keeps the tag of the open it repeats. Outside a tagged open [current] is null.
 *
 * Fork plan entry: R82.
 */
object CameraOpenTag : CallbackTag()
