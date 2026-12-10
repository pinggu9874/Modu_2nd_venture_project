"""Same-origin session login for the local teacher input dashboard."""
from django.contrib.auth import authenticate, login, logout
from django.http import JsonResponse
from django.middleware.csrf import get_token
from django.views.decorators.cache import never_cache
from django.views.decorators.csrf import csrf_protect
from django.views.decorators.http import require_GET, require_POST
from .json_input import decode_json, InvalidJSONInput, MAX_JSON_BYTES


def actor_changed(request):
    expected = request.headers.get('X-Workflow-Actor')
    actual = str(request.user.pk) if request.user.is_authenticated else None
    return expected is not None and expected != actual


@never_cache
@require_GET
def session_status(request):
    return JsonResponse({'authenticated': request.user.is_authenticated,
                         'username': request.user.username if request.user.is_authenticated else None,
                         'user_id': request.user.pk if request.user.is_authenticated else None,
                         'csrf_token': get_token(request)})


@never_cache
@require_POST
@csrf_protect
def session_login(request):
    if actor_changed(request):
        return JsonResponse({'code': 'actor_changed'}, status=403)
    if request.content_type != 'application/json':
        return JsonResponse({'detail': 'JSON required'}, status=415)
    try:
        data = decode_json(request.read(MAX_JSON_BYTES + 1), request.encoding)
        if not isinstance(data, dict) or set(data) != {'username', 'password'}:
            raise ValueError()
        if not isinstance(data['username'], str) or not 1 <= len(data['username']) <= 150:
            raise ValueError()
        if not isinstance(data['password'], str) or not 1 <= len(data['password']) <= 1024:
            raise ValueError()
    except (ValueError, TypeError, InvalidJSONInput):
        return JsonResponse({'detail': 'Invalid login request'}, status=400)
    user = authenticate(request, username=data['username'], password=data['password'])
    if user is None:
        return JsonResponse({'detail': 'Check username and password'}, status=403)
    login(request, user)
    return JsonResponse({'authenticated': True, 'username': user.username, 'user_id': user.pk, 'csrf_token': get_token(request)})


@never_cache
@require_POST
@csrf_protect
def session_logout(request):
    if actor_changed(request):
        return JsonResponse({'code': 'actor_changed'}, status=403)
    logout(request)
    return JsonResponse({'authenticated': False, 'csrf_token': get_token(request)})
