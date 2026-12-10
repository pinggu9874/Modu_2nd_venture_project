"""A signed server clock anchor, bound to one actor, share and boot. No sensor authority."""
from datetime import timedelta
from django.core import signing
from fieldops import services as field

SALT = 'student-safety.share.clock.1'

def issue(share, actor, params, feed):
    if not params:
        return feed
    if set(params) != {'boot', 'mono'}:
        field.bad('invalid_clock_parameters')
    boot = field.uid(params['boot'])
    try:
        mono = int(params['mono'])
    except (TypeError,ValueError):
        field.bad('invalid_monotonic_time')
    field.integer(mono,0,2**53-1)
    if feed['allowed']:
        feed['student_clock'] = signing.dumps({
            'share': str(share.pk), 'event': str(share.event_id), 'owner': actor.pk, 'boot': str(boot),
            'mono': mono, 'server': feed['server_time'], 'until': feed['capture_until']
        },salt=SALT)
    return feed

def interval(raw, share, owner_id):
    data = raw['clock']
    field.keys(data, ('ticket','rtt_ms'))
    delay = field.integer(data['rtt_ms'], 0, 10000)
    ticket = data['ticket']
    if not isinstance(ticket,str) or len(ticket)>2048:
        field.bad('invalid_student_clock')
    try:
        anchor = signing.loads(ticket,salt=SALT)
    except signing.BadSignature:
        field.bad('invalid_student_clock')
    if (anchor['share'],anchor['event'],anchor['owner'],anchor['boot']) != (
            str(share.pk),str(share.event_id),owner_id,raw['boot_id']):
        field.bad('student_clock_scope')
    diff = raw['monotonic_ms'] - anchor['mono']
    if not 0 <= diff <= 60000 or delay > diff:
        field.bad('student_monotonic_out_of_range')
    high = field.instant(anchor['server']) + timedelta(milliseconds=diff)
    low = high - timedelta(milliseconds=delay)
    return low,high,field.instant(anchor['until']),delay

