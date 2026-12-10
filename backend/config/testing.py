"""Backend-specific fault fixtures; real contention is tested separately on PG."""
from django.db import OperationalError, connection

def retryable_database_error():
    if connection.vendor == 'postgresql':
        from psycopg.errors import LockNotAvailable
        error = OperationalError('synthetic PostgreSQL lock timeout')
        error.__cause__ = LockNotAvailable('synthetic PostgreSQL lock timeout')
        return error
    return OperationalError('database is locked')
