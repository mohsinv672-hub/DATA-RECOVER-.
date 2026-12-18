import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

void main() => runApp(MaterialApp(
      debugShowCheckedModeBanner: false,
      theme: ThemeData(colorSchemeSeed: Colors.teal, useMaterial3: true),
      home: const Home(),
    ));

class Home extends StatefulWidget {
  const Home({super.key});
  @override
  State<Home> createState() => _HomeState();
}

class _HomeState extends State<Home> {
  static const ch = MethodChannel('recover');
  String info = 'Pendrive / card reader OTG se lagao, phir Connect dabao';
  int p = 0, jpg = 0, png = 0, mb = 0, err = 0, totalMb = 0;
  bool connected = false, busy = false, scanned = false;

  @override
  void initState() {
    super.initState();
    ch.setMethodCallHandler((c) async {
      final a = c.arguments;
      setState(() {
        if (c.method == 'progress') {
          p = a['p'];
          jpg = a['jpg'];
          png = a['png'];
          mb = a['mb'];
          err = a['err'];
          info = 'Scan ho raha hai... $p%';
        } else if (c.method == 'scanDone') {
          busy = false;
          scanned = true;
          jpg = a['jpg'];
          png = a['png'];
          p = 100;
          info = 'Scan complete: $jpg JPG, $png PNG mili';
        } else if (c.method == 'stopped') {
          busy = false;
          if (a['reconnect'] == true) {
            connected = false;
            info = 'Stop ho gaya. Dobara Connect dabao';
          } else {
            info = 'Stop ho gaya';
          }
        } else if (c.method == 'saved') {
          info = 'Save ho rahi hain: ${a['n']}/${a['t']}';
        } else if (c.method == 'done') {
          busy = false;
          info = '$a files save hui\nDownloads > Recovered folder me dekho';
        }
      });
    });
  }

  Future<void> connect() async {
    try {
      final r = await ch.invokeMethod('connect');
      final gb = (r['blocks'] * r['bs'] / 1e9).toStringAsFixed(1);
      setState(() {
        totalMb = (r['blocks'] * r['bs'] / 1048576).round();
        connected = true;
        info = 'Connected: $gb GB drive. Ab Scan dabao';
      });
    } on PlatformException catch (e) {
      setState(() => info = 'Error: ${e.message}');
    }
  }

  Future<void> scan() async {
    setState(() {
      busy = true;
      scanned = false;
      p = 0;
      jpg = 0;
      png = 0;
      mb = 0;
      err = 0;
    });
    await ch.invokeMethod('scan');
  }

  Future<void> save() async {
    setState(() => busy = true);
    await ch.invokeMethod('save');
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Data Recover')),
      body: Padding(
        padding: const EdgeInsets.all(20),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(info, style: const TextStyle(fontSize: 16)),
            const SizedBox(height: 16),
            LinearProgressIndicator(value: p / 100),
            const SizedBox(height: 8),
            Text('JPG: $jpg    PNG: $png'),
            Text('Position: $mb / $totalMb MB    Read errors: $err'),
            const SizedBox(height: 24),
            FilledButton(
                onPressed: busy ? null : connect, child: const Text('1. Connect')),
            const SizedBox(height: 10),
            FilledButton(
                onPressed: (connected && !busy) ? scan : null,
                child: const Text('2. Scan')),
            const SizedBox(height: 10),
            FilledButton(
                onPressed: (scanned && connected && !busy) ? save : null,
                child: const Text('3. Save All')),
            const SizedBox(height: 10),
            OutlinedButton(
                onPressed: busy
                    ? () {
                        ch.invokeMethod('stop');
                        setState(() => info = 'Stop ho raha hai... 5 sec ruko');
                      }
                    : null,
                child: const Text('Stop')),
            const Spacer(),
            const Text(
              'Tip: recovered files kabhi usi pendrive pe save nahi hoti, phone me hi aati hain.',
              style: TextStyle(fontSize: 12),
            ),
          ],
        ),
      ),
    );
  }
}
