import os
from django.core.wsgi import get_wsgi_application

os.environ.setdefault('DJANGO_SETTINGS_MODULE', 'config.settings')
application = get_wsgi_application()

# The review WSGI deployment preloads its route configuration before taking traffic.
from django.urls import get_resolver
get_resolver().url_patterns
