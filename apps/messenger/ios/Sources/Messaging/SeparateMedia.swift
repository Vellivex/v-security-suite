// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

extension VxSeparateCopies {
    // Called once per selected contact, after rechecking that contact's
    // current signed identity and timers. Never cache or reuse the upload.
    func upload(_ output: StudioOutput, for target: VxScheduleTarget, server: String,
                transport: StudioTransport) async throws -> Data {
        guard targets.contains(target), !output.isCourier else { throw VxFailure.changed }
        let lifetime = duration(for:target)
        let inner = try await StudioAttachment.upload(output,server:server,transport:transport)
        return lifetime == 0 ? inner : try StudioTimed.wrap(inner,duration:lifetime,server:server)
    }
}
