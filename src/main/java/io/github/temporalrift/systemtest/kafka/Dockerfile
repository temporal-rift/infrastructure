FROM apache/kafka:3.7.0 AS kafka
FROM maven:4.0.0-rc-7-eclipse-temurin-26 AS build
COPY --from=kafka /opt/kafka/libs/kafka-clients-*.jar /libs/
COPY *.java /src/
RUN javac --release 21 -cp '/libs/*' -d /classes /src/*.java

FROM kafka
COPY --from=build /classes /classes
USER 1000:1000
ENTRYPOINT ["java","-Xmx128m","-cp","/classes:/opt/kafka/libs/*","io.github.temporalrift.systemtest.kafka.ProvisionBroker"]
CMD ["/kafka-topics.properties"]
