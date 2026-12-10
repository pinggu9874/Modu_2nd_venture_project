from .settings import *
SESSION_COOKIE_SECURE = True
CSRF_COOKIE_SECURE = True
SECURE_PROXY_SSL_HEADER = ('HTTP_X_FORWARDED_PROTO', 'https')
CSRF_TRUSTED_ORIGINS = ['https://' + os.environ['DEMO_HOST']] if 'DEMO_HOST' in os.environ else ['https://' + ALLOWED_HOSTS[0]]
