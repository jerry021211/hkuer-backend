param([string]$ContainerName='hkuer-rabbitmq')
$ErrorActionPreference='Stop'
# Reuse the existing broker and its persisted data, users, and queues.
$state = docker inspect --format '{{.State.Running}}' $ContainerName
if($LASTEXITCODE -ne 0){throw "Cannot inspect $ContainerName. Start Docker Desktop and ensure the project RabbitMQ container exists."}
if($state -ne 'true') {
    docker start $ContainerName | Out-Null
    if($LASTEXITCODE -ne 0){throw "Failed to start $ContainerName"}
}
for($attempt=0;$attempt -lt 12;$attempt++) {
    docker exec $ContainerName rabbitmq-diagnostics -q ping 2>$null | Out-Null
    if($LASTEXITCODE -eq 0){Write-Output "RabbitMQ ready: $ContainerName";return}
    Start-Sleep -Seconds 2
}
throw "RabbitMQ did not become ready: $ContainerName"
