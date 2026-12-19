# Web Platform

Java 17 / Spring Boot web storefront for Smart Product Advisor, handling user accounts, product catalog display, Flyway database migrations, and HTTP integration with `ai-service/`.

## Quick Start (Windows PowerShell)

```powershell
# Run tests
.\mvnw.cmd test

# Configure MySQL environment variables listed in .env.example, then run:
.\mvnw.cmd spring-boot:run
```

By default, the web server listens on `127.0.0.1:8080`. See the root [README.md](../README.md) for the overall project overview.
