# Pure ASCII Windows PowerShell 5.1 dev CLI for gsm2sip.
param(
    [Parameter(Position = 0)]
    [ValidateSet("check", "invariants", "test-tools", "test-native", "docker-image", "docker-pjsip-test", "docker-android-build")]
    [string]$Task = "check"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path -LiteralPath (Join-Path -Path $PSScriptRoot -ChildPath "..")).Path
$DockerImage = "gsm2sip-pjsip-builder:latest"

function Invoke-Invariants {
    Write-Host "=== [1] Checking invariants ==="
    python (Join-Path -Path $RepoRoot -ChildPath "tools\check_invariants.py")
    if ($LASTEXITCODE -ne 0) {
        throw "Invariant check failed (exit code $LASTEXITCODE)"
    }
}

function Invoke-ToolTests {
    Write-Host "=== [2] Running Python tool unit tests ==="
    $toolsDir = Join-Path -Path $RepoRoot -ChildPath "tools"
    python -m unittest discover -s $toolsDir -p "test_*.py" -v
    if ($LASTEXITCODE -ne 0) {
        throw "Python tool unit tests failed (exit code $LASTEXITCODE)"
    }
}

function Invoke-NativeTests {
    $cmakeFile = Join-Path -Path $RepoRoot -ChildPath "native\CMakeLists.txt"
    if (-not (Test-Path -LiteralPath $cmakeFile)) {
        Write-Host "=== [3] Native C++ host tests: not yet present (skipped) ==="
        return
    }
    Write-Host "=== [3] Building and running native C++ host tests ==="
    $srcDir = Join-Path -Path $RepoRoot -ChildPath "native"
    $buildDir = Join-Path -Path $RepoRoot -ChildPath "native\build-host"
    cmake -S $srcDir -B $buildDir -G Ninja -DCMAKE_BUILD_TYPE=Debug -DCMAKE_EXPORT_COMPILE_COMMANDS=ON
    if ($LASTEXITCODE -ne 0) {
        throw "CMake configure failed (exit code $LASTEXITCODE)"
    }
    cmake --build $buildDir
    if ($LASTEXITCODE -ne 0) {
        throw "CMake build failed (exit code $LASTEXITCODE)"
    }
    ctest --test-dir $buildDir --output-on-failure
    if ($LASTEXITCODE -ne 0) {
        throw "CTest failed (exit code $LASTEXITCODE)"
    }
}

function Assert-DockerRunning {
    docker info *> $null
    if ($LASTEXITCODE -ne 0) {
        throw "Docker daemon is not reachable. Start Docker Desktop and retry."
    }
}

function Invoke-DockerImage {
    Assert-DockerRunning
    Write-Host "=== Building Docker image $DockerImage ==="
    $dockerfile = Join-Path -Path $RepoRoot -ChildPath "native\Dockerfile"
    docker build -f $dockerfile -t $DockerImage $RepoRoot
    if ($LASTEXITCODE -ne 0) {
        throw "Docker build failed (exit code $LASTEXITCODE)"
    }
}

function Invoke-DockerPjsipTest {
    Assert-DockerRunning
    Write-Host "=== Running PJSIP 2.18 Linux integration tests in Docker ==="
    docker run --rm -v "${RepoRoot}:/work" -w /work $DockerImage bash -lc "./native/build-pjsip.sh --target=linux-test"
    if ($LASTEXITCODE -ne 0) {
        throw "Docker PJSIP Linux test failed (exit code $LASTEXITCODE)"
    }
}

function Invoke-DockerAndroidBuild {
    Assert-DockerRunning
    Write-Host "=== Building PJSIP 2.18 (arm64-v8a) and pjsipDebug APK in Docker ==="
    docker run --rm -v "${RepoRoot}:/work" -w /work $DockerImage bash -lc "./native/build-pjsip.sh --target=android && ./gradlew testPjsipDebugUnitTest assemblePjsipDebug --no-daemon"
    if ($LASTEXITCODE -ne 0) {
        throw "Docker Android build failed (exit code $LASTEXITCODE)"
    }
}

switch ($Task) {
    "invariants" {
        Invoke-Invariants
    }
    "test-tools" {
        Invoke-ToolTests
    }
    "test-native" {
        Invoke-NativeTests
    }
    "check" {
        Invoke-Invariants
        Invoke-ToolTests
        Invoke-NativeTests
        Write-Host "=== ALL CHECKS PASSED ==="
    }
    "docker-image" {
        Invoke-DockerImage
    }
    "docker-pjsip-test" {
        Invoke-DockerPjsipTest
    }
    "docker-android-build" {
        Invoke-DockerAndroidBuild
    }
}
