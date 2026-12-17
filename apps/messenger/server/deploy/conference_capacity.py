# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline estimate for one SFU call. Never changes a budget or enables traffic."""
import argparse
import json


def estimate(*, people, seconds, audio_kbps, video_kbps, remote_videos, overhead_percent,
             remaining_bytes=None, reserve_bytes=None):
    """Assume each caller publishes once and receives audio from every other caller."""
    if any(type(x) is not int or x < 0 for x in
           (people, seconds, audio_kbps, video_kbps, remote_videos, overhead_percent)):
        raise ValueError("Supply whole non-negative numbers.")
    if not 2 <= people <= 20 or not seconds or not audio_kbps:
        raise ValueError("Specify 2 to 20 callers, a duration and an audio rate.")
    if remote_videos >= people or bool(remote_videos) != bool(video_kbps):
        raise ValueError("Specify how many other cameras each caller receives, or zero for audio only.")
    # Decimal kbit/s, rounded up to a whole byte once per direction.
    def traffic(kbps):
        return (kbps * 125 * seconds * (100 + overhead_percent) + 99) // 100

    receive_kbps = people * (audio_kbps + video_kbps)
    send_kbps = people * ((people - 1) * audio_kbps + remote_videos * video_kbps)
    incoming, outgoing = traffic(receive_kbps), traffic(send_kbps)
    result = dict(incoming_bytes=incoming, outgoing_bytes=outgoing, combined_bytes=incoming + outgoing,
                  payload_send_kbps=send_kbps, unreserved_bytes=None, outgoing_estimate_fits=None)
    if remaining_bytes is not None or reserve_bytes is not None:
        if (type(remaining_bytes) is not int or type(reserve_bytes) is not int
                or not 0 <= reserve_bytes <= remaining_bytes):
            raise ValueError("Supply both the remaining allowance and a valid reserve for other workloads.")
        available = remaining_bytes - reserve_bytes
        result.update(unreserved_bytes=available, outgoing_estimate_fits=outgoing <= available)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("people", "seconds", "audio-kbps", "video-kbps", "remote-videos", "overhead-percent"):
        parser.add_argument("--" + name, type=int, required=True)
    parser.add_argument("--remaining-bytes", type=int, help="Verified shared outbound allowance left this month")
    parser.add_argument("--reserve-bytes", type=int, help="Keep this much available for other uses and relays")
    args = parser.parse_args()
    try:
        result = estimate(**vars(args))
    except ValueError as error:
        parser.error(str(error))
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    main()
