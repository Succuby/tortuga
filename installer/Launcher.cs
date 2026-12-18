// Tortuga.exe - starts the vault (bundled Java runtime, no console window) and acts as its crash watchdog:
// if the vault exits with an error it is restarted; a normal Quit (exit code 0) ends it.
// "Tortuga.exe --uninstall" removes the program, shortcuts and auto-start. Backups and the catalog are kept.

using System;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

[assembly: AssemblyTitle("Tortuga")]
[assembly: AssemblyProduct("Tortuga")]
[assembly: AssemblyVersion("0.1.0.0")]

namespace TortugaLauncher
{
    static class Program
    {
        [STAThread]
        static int Main(string[] args)
        {
            string self = Application.ExecutablePath;
            string dir = Path.GetDirectoryName(self);
            if (args.Length > 0 && args[0] == "--uninstall") return Uninstall(dir);

            string java = Path.Combine(dir, "runtime\\bin\\javaw.exe");
            if (!File.Exists(java)) { MessageBox.Show("Tortuga's Java runtime is missing. Please reinstall Tortuga.", "Tortuga"); return 1; }

            string extra = string.Join(" ", args);
            DateTime windowStart = DateTime.Now; int crashes = 0;
            while (true)
            {
                ProcessStartInfo psi = new ProcessStartInfo(java,
                    "-Xmx768m -Dfile.encoding=UTF-8 -cp \"" + Path.Combine(dir, "app") + "\\*\" tortuga.desktop.MainKt " + extra);
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
                psi.WorkingDirectory = dir;
                psi.EnvironmentVariables["TORTUGA_EXE"] = self;
                Process p = Process.Start(psi);
                p.WaitForExit();
                if (p.ExitCode == 0) return 0;               // user chose Quit, or another copy is already running
                if ((DateTime.Now - windowStart).TotalMinutes > 10) { windowStart = DateTime.Now; crashes = 0; }
                if (++crashes > 8) return p.ExitCode;        // crashing in a loop - stop trying until next sign-in
                extra = "--tray";                           // restarts stay quietly in the tray
                Thread.Sleep(5000);
            }
        }

        static int Uninstall(string dir)
        {
            if (MessageBox.Show("Remove Tortuga from this PC?\n\nYour backups and their drives are not touched.", "Tortuga", MessageBoxButtons.YesNo) != DialogResult.Yes) return 0;
            foreach (Process p in Process.GetProcessesByName("javaw")) { try { if (p.MainModule.FileName.StartsWith(dir, StringComparison.OrdinalIgnoreCase)) p.Kill(); } catch { } }
            try { using (RegistryKey k = Registry.CurrentUser.OpenSubKey("Software\\Microsoft\\Windows\\CurrentVersion\\Run", true)) if (k != null) k.DeleteValue("Tortuga", false); } catch { }
            try { Registry.CurrentUser.DeleteSubKeyTree("Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Tortuga", false); } catch { }
            foreach (string lnk in new string[] {
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "Tortuga.lnk"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), "Tortuga.lnk") })
                try { File.Delete(lnk); } catch { }
            Process.Start(new ProcessStartInfo("cmd.exe", "/c timeout /t 2 >nul & rmdir /s /q \"" + dir + "\"") { CreateNoWindow = true, UseShellExecute = false });
            return 0;
        }
    }
}
