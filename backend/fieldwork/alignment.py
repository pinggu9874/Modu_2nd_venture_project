"""Phone receive-time anchors expose, rather than hide, unknown glass capture latency."""
from datetime import timedelta
from django.shortcuts import get_object_or_404
from fieldops import services as field, blobs
from fieldops.models import FieldPacket
from observations.media_wire import parse_packet


def video_time(event, row):
    anchor = FieldPacket.objects.filter(
        binding__session__event=event, kind='clock_anchor', clock_skew=False,
        payload__video_source_id=str(row.source_id), payload__stream_id=str(row.stream_id)
    ).order_by('received_at', 'id').first()
    result = {'observed_at': None, 'time_uncertain': True,
              'time_basis': 'server_receipt_only', 'capture_latency_ms': None}
    if anchor is None:
        return result
    _, _, terminal, frames = parse_packet(blobs.media_raw(row))
    if terminal or not frames:
        return {**result, 'anchor_id': str(anchor.pk)}
    offset = frames[0][0] - anchor.payload['first_pts_us']
    if abs(offset) > 86400 * 1000000:
        return {**result, 'reason': 'presentation_time_discontinuity'}
    estimate = anchor.observed_at + timedelta(microseconds=offset)
    result.update(
        estimated_phone_time=field.iso(estimate),
        estimated_phone_end=field.iso(anchor.observed_at + timedelta(microseconds=frames[-1][0] - anchor.payload['first_pts_us'])),
        anchor_id=str(anchor.pk), time_basis='phone_receive_anchor_plus_pts',
        anchor_error_ms=anchor.payload['anchor_error_ms'], capture_latency_ms=None)
    return result
