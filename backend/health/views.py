from django.db import DatabaseError, connection
from rest_framework.decorators import api_view, permission_classes
from rest_framework.permissions import AllowAny
from rest_framework.response import Response


@api_view(['GET'])
@permission_classes([AllowAny])
def healthz(request):
    response = Response({'status': 'ok', 'stage': 'environment', 'student_data': False})
    response['Cache-Control'] = 'no-store'
    return response


@api_view(['GET'])
@permission_classes([AllowAny])
def readyz(request):
    try:
        with connection.cursor() as cursor:
            cursor.execute('SELECT 1')
            cursor.fetchone()
    except DatabaseError:
        response = Response({'status': 'not_ready', 'database': 'unavailable'}, status=503)
    else:
        response = Response({'status': 'ready', 'database': 'connected'})
    response['Cache-Control'] = 'no-store'
    return response
