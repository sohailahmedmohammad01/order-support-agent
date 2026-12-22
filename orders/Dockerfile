FROM eclipse-temurin:17-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -q -B dependency:go-offline
COPY src src
RUN ./mvnw -q -B -DskipTests package

FROM eclipse-temurin:17-jre
RUN useradd --no-create-home app && mkdir /data && chown app /data
USER app
COPY --from=build /src/target/orders.jar /orders.jar
ENV ORDERS_DB=jdbc:h2:file:/data/orders
EXPOSE 8080
CMD ["java", "-jar", "/orders.jar"]
