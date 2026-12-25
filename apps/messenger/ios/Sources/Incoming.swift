// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

extension VxMessenger {
    /// Only observe while this protection gate is open. All network and local
    /// state checks are repeated before the user can interact with a call.
    func observeInvitations() {
        matrix.onInvitation = { [weak self] room in
            guard let self, !self.maximumRequested, self.ready, !self.lockedOut, !self.blocked.contains(room.peer),
                  !self.calls.visible, !self.conference.busy, self.notice == nil else { return }
            self.notice = "A chat invitation is waiting in Chats."
        }
        matrix.onForegroundEvent = { [weak self] event in
            Task { @MainActor [weak self] in await self?.reviewIncoming(event) }
        }
    }

    private func mayShow(_ event: VxMatrixEvent) -> Bool {
        !maximumRequested && ready && !lockedOut && !calls.visible && !conference.busy && !blocked.contains(event.sender)
            && event.pair.owner == userID && event.pair.peer == event.sender
            && selected?.id != event.pair.roomID && VxForegroundCalls.fresh(stamp:event.timestamp,now:vxNow())
            && (pendingCall?.expires ?? 0) <= vxNow() && matrix.rooms.contains {
                $0.id == event.pair.roomID && $0.peer == event.sender && $0.trusted && !$0.invited
            }
    }

    private func reviewIncoming(_ event: VxMatrixEvent) async {
        do {
            guard mayShow(event), let prior = try savedRoom(event.pair.roomID), prior.verified, prior.canSend else { return }
            let directory = try await signedDirectory(event.pair)
            guard mayShow(event), directory == prior.pair else { return }
            let log = try await logFor(event.pair)
            guard mayShow(event), let latest = try savedRoom(event.pair.roomID),
                  let review = try previews.preview(event,conversation:latest,directory:directory,log:log)
                else { return }
            pendingCall = review
        } catch {
            // No banner and no disclosure of unverified peers.
            if case VxLog.Issue.conflict = error { recordLogConflict() }
        }
    }

    func reviewPending(_ item: VxForegroundInvite) async {
        guard !maximumRequested, pendingCall?.id == item.id, item.expires > vxNow(), !calls.visible, !conference.busy, !busy, !delivering else { return }
        pendingCall = nil
        do { try await takingIncoming(item.event) }
        catch {
            if !maximumRequested, ready, !lockedOut, !blocked.contains(item.peer), item.expires > vxNow(), !calls.visible, !conference.busy, pendingCall == nil {
                pendingCall = item
            }
        }
    }
}
