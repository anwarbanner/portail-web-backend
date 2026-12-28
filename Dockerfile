# ── Stage 1 : Build avec Maven ───────────────────────────────────────────────
FROM maven:3.9-eclipse-temurin-17-alpine AS builder
WORKDIR /app

# Télécharger les dépendances en premier (cache Docker)
COPY pom.xml .
RUN mvn dependency:go-offline -B -q

# Compiler sans les tests
COPY src ./src
RUN mvn clean package -DskipTests -B -q

# ── Stage 2 : Image runtime légère ───────────────────────────────────────────
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

# Utilisateur non-root
RUN addgroup -S spring && adduser -S spring -G spring

# Copier uniquement le JAR final
COPY --from=builder /app/target/*.jar app.jar

# Répertoire pour les PDFs uploadés
RUN mkdir -p storage/normes && chown -R spring:spring /app

USER spring
EXPOSE 8080

ENTRYPOINT ["java", "-jar", "app.jar"]
