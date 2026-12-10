"""Bind a successful HTTP response to the exact browser workflow request.

This is an authenticated response contract, not a signature or a new database
receipt. Existing normalized receipt digests remain the idempotency authority.
Call only after command authorization / receipt lookup has succeeded.
"""
import hashlib
import json
import uuid


def confirmation(actor, event_id, kind, raw_command, invitation_id=None):
    canonical = json.dumps(raw_command, sort_keys=True, separators=(',', ':'),
                           ensure_ascii=True)
    result = {
        'version': 'workflow-confirmation-v039',
        'actor_id': actor.pk,
        'event_id': str(uuid.UUID(str(event_id))),
        'request_id': str(uuid.UUID(raw_command['request_id'])),
        'kind': kind,
        'command_digest': hashlib.sha256(canonical.encode('utf-8')).hexdigest(),
    }
    if invitation_id is not None:
        result['invitation_id'] = str(uuid.UUID(str(invitation_id)))
    return result
