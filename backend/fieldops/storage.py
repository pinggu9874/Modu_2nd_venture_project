"""Logical admission counters. Call reserve() inside the record insertion transaction."""
import os
import shutil
from pathlib import Path
from django.conf import settings
from django.db import transaction
from django.db.models import F
from .models import StorageUsage


def limits():
    return {key:int(getattr(settings,key,os.environ.get(key,default))) for key,default in {
        'FIELD_STORAGE_LIMIT_BYTES':256<<20,'MEDIA_SOURCE_LIMIT_BYTES':128<<20,'EVENT_STORAGE_LIMIT_BYTES':256<<20,
        'TOTAL_STORAGE_LIMIT_BYTES':512<<20,'MEDIA_SOURCE_PACKETS':50000,'MEDIA_TOTAL_PACKETS':100000,
        'STORAGE_MIN_FREE_PERCENT':10}.items()}


def free_ok(policy,incoming=0):
    path=getattr(settings,'SAFETY_MEDIA_ROOT',os.environ.get('SAFETY_MEDIA_ROOT')) or os.environ.get('SAFETY_DISK_PROBE','/')
    disk=shutil.disk_usage(path)
    return (disk.free-incoming)*100 >= disk.total*policy['STORAGE_MIN_FREE_PERCENT']


def usage(key):
    return StorageUsage.objects.filter(pk=key).first() or StorageUsage(scope=key)


def reserve(event,source,size,count,kind,terminal=False):
    assert transaction.get_connection().in_atomic_block
    policy=limits()
    # A strict shared cap still needs atomic arbitration. Counters replace full-table scans.
    scopes=['global','event:'+str(event),'source:'+str(source)]
    from django.db.models import Case, When, IntegerField
    ranking = Case(*(When(scope=key, then=i) for i,key in enumerate(scopes)), output_field=IntegerField())
    # All reservers lock global first. If an event/source counter is new, start
    # from the same order instead of lock-upgrading a partly initialized set.
    rows = list(StorageUsage.objects.select_for_update().filter(scope__in=scopes).order_by(ranking))
    if len(rows) == len(scopes):
        glob,evt,src = rows
    else:
        glob,evt,src = [StorageUsage.objects.select_for_update().get_or_create(scope=key)[0] for key in scopes]
    if not terminal:
        if not free_ok(policy,size) or glob.total+size>policy['TOTAL_STORAGE_LIMIT_BYTES'] or evt.total+size>policy['EVENT_STORAGE_LIMIT_BYTES']:
            return False
        if kind=='field' and glob.field_bytes+size>policy['FIELD_STORAGE_LIMIT_BYTES']:return False
        if kind=='media' and (src.media_bytes+size>policy['MEDIA_SOURCE_LIMIT_BYTES'] or src.media_packets+count>policy['MEDIA_SOURCE_PACKETS'] or glob.media_packets+count>policy['MEDIA_TOTAL_PACKETS']):return False
    amount=kind+'_bytes'; packets=kind+'_packets'
    StorageUsage.objects.filter(scope__in=scopes).update(**{amount:F(amount)+size,packets:F(packets)+count})
    return True
