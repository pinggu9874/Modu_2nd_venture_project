import os
TEMPLATES = [{'BACKEND':'django.template.backends.django.DjangoTemplates','APP_DIRS':True}]
SYNTHETIC_REPORT_EVENT_IDS = frozenset(s.strip() for s in os.environ.get('DEMO_REPORT_EVENT_IDS','').split(',') if s.strip())
from django.core.exceptions import ImproperlyConfigured

SECRET_KEY = os.environ.get('DJANGO_SECRET_KEY', '')
if len(SECRET_KEY) < 50 or SECRET_KEY.startswith('GENERATE_'):
    raise ImproperlyConfigured('Generate a private .env with scripts/init_env.py')
DEBUG = False
ALLOWED_HOSTS = [h.strip() for h in os.environ.get('DJANGO_ALLOWED_HOSTS', 'localhost,127.0.0.1,api').split(',') if h.strip()]
if '*' in ALLOWED_HOSTS:
    raise ImproperlyConfigured('Explicit ALLOWED_HOSTS required')
INSTALLED_APPS = ['django.contrib.auth', 'django.contrib.contenttypes', 'django.contrib.sessions', 'rest_framework', 'health', 'observations', 'risk_reviews', 'gatherings', 'enrollment', 'operations']
INSTALLED_APPS += ['fieldops', 'fieldwork']
MIDDLEWARE = ['django.middleware.security.SecurityMiddleware', 'django.contrib.sessions.middleware.SessionMiddleware', 'django.middleware.common.CommonMiddleware', 'django.middleware.csrf.CsrfViewMiddleware', 'django.contrib.auth.middleware.AuthenticationMiddleware', 'django.middleware.clickjacking.XFrameOptionsMiddleware']
ROOT_URLCONF = 'config.urls'
WSGI_APPLICATION = 'config.wsgi.application'
DATABASES = {'default': {
    'ENGINE': 'django.db.backends.postgresql',
    'NAME': os.environ['POSTGRES_DB'], 'USER': os.environ['POSTGRES_USER'],
    'PASSWORD': os.environ['POSTGRES_PASSWORD'], 'HOST': os.environ.get('POSTGRES_HOST', 'db'),
    'PORT': '5432', 'CONN_MAX_AGE': 60, 'OPTIONS': {'connect_timeout': 3},
}}
REST_FRAMEWORK = {
    'DEFAULT_AUTHENTICATION_CLASSES': ['rest_framework.authentication.SessionAuthentication'],
    'DEFAULT_PERMISSION_CLASSES': ['rest_framework.permissions.IsAuthenticated'],
    'DEFAULT_RENDERER_CLASSES': ['rest_framework.renderers.JSONRenderer'],
}
LANGUAGE_CODE = 'ko-kr'
TIME_ZONE = 'Asia/Seoul'
USE_TZ = True
DEFAULT_AUTO_FIELD = 'django.db.models.BigAutoField'
SESSION_COOKIE_HTTPONLY = True
SESSION_COOKIE_SAMESITE = 'Lax'
X_FRAME_OPTIONS = 'DENY'
# Metadata-only ingestion. Raw media uploads require a separate, bounded pipeline.
DATA_UPLOAD_MAX_MEMORY_SIZE = 32768
# Dedicated, authenticated review deployments may admit explicitly seeded synthetic shares.
SAFETY_REVIEW_SYNTHETIC = os.environ.get('SAFETY_REVIEW_SYNTHETIC') == '1'

# Optional event-scoped duty phone numbers, provisioned only in the private trial runtime.
import json
DEMO_EVENT_CONTACTS = json.loads(os.environ.get('DEMO_EVENT_CONTACTS') or '{}')
if not isinstance(DEMO_EVENT_CONTACTS, dict):
    raise ImproperlyConfigured('DEMO_EVENT_CONTACTS must be an object')
