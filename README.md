# ImageDrop

Transfer images from Android to macOS/Linux over WiFi.

## Quick Start

### 1. Set up the CLI tool (macOS/Linux)

```bash
cd imagedrop-cli
pip install -r requirements.txt
python imagedrop.py
```

The CLI will display your IP address and start listening for connections.

### 2. Install the Android app

1. Open the `ImageDrop` folder in Android Studio
2. Build and install the APK on your Android device
3. Ensure both devices are on the same WiFi network

### 3. Transfer files

1. On your computer: Run `python imagedrop.py` in the directory where you want files saved
2. On your phone: Open Gallery → Select images → Share → ImageDrop
3. The app will auto-discover your computer and transfer the files
4. After transfer, choose whether to delete the originals from your phone

## Project Structure

```
transfer/
├── imagedrop-cli/          # Python CLI for receiving files
│   ├── imagedrop.py        # Main script
│   └── requirements.txt    # Dependencies (zeroconf)
│
└── ImageDrop/              # Android app
    └── app/
        └── src/main/
            ├── java/com/imagedrop/
            │   ├── MainActivity.kt      # Main UI
            │   ├── ServiceDiscovery.kt  # mDNS discovery
            │   └── FileUploader.kt      # HTTP upload
            └── res/                     # Layouts & resources
```

## How It Works

1. **Discovery**: The CLI advertises itself via mDNS (Bonjour) on `_imagedrop._tcp`
2. **Connection**: Android app discovers services using NsdManager
3. **Transfer**: Files are sent via HTTP multipart POST to `/upload`
4. **Metadata**: Original timestamps are preserved via HTTP headers

## Requirements

### CLI (macOS/Linux)
- Python 3.8+
- `zeroconf` library

### Android
- Android 7.0+ (API 24)
- Same WiFi network as the computer

## Usage Examples

### Receive files in current directory
```bash
python imagedrop.py
```

### Receive on a specific port
```bash
python imagedrop.py --port 8080
```

### Test with curl
```bash
curl -X POST -F "files=@photo.jpg" http://localhost:PORT/upload
```

## Troubleshooting

### "No receivers found"
- Ensure both devices are on the same WiFi network
- Check if `imagedrop.py` is running
- Some corporate networks block mDNS - try using a mobile hotspot

### Transfer fails
- Check firewall settings on macOS (allow incoming connections)
- Ensure the CLI is running before sharing from Android

### Can't delete files
- Android may require additional permissions or the files might be in a protected location
