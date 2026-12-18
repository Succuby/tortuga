// Tortuga-Setup.exe - one-click installer. No admin rights needed.
// Unpacks the embedded payload (Java runtime + Tortuga + watchdog launcher) into
// %LOCALAPPDATA%\Programs\Tortuga, adds shortcuts, auto-start and an uninstall entry, then starts Tortuga.

using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

[assembly: AssemblyTitle("Tortuga Setup")]
[assembly: AssemblyProduct("Tortuga")]
[assembly: AssemblyVersion("0.1.0.0")]

namespace TortugaSetup
{
    class SetupForm : Form
    {
        const string Version = "0.1.0";
        static readonly Color Green = Color.FromArgb(111, 143, 118);
        static readonly Color Dim = Color.FromArgb(136, 136, 136);
        static readonly string InstallDir = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs\\Tortuga");

        Label status;
        ProgressBar bar;
        Button go;
        CheckBox desktop, launch;

        SetupForm()
        {
            Text = "Tortuga Setup";
            FormBorderStyle = FormBorderStyle.FixedSingle;
            MaximizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            ClientSize = new Size(520, 330);
            BackColor = Color.Black;
            ForeColor = Color.FromArgb(221, 214, 199);
            Font = new Font("Segoe UI", 10f);
            try { Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); } catch { }

            Label logo = new Label();
            logo.Text = "TORTUGA";
            logo.Font = new Font("Segoe UI", 20f, FontStyle.Bold);
            logo.AutoSize = true;
            logo.Location = new Point(24, 20);
            Controls.Add(logo);

            Label info = new Label();
            info.Text = "Your home backup vault. Family phones back up here over Wi-Fi.\n" +
                        "Runs quietly in the tray and starts with Windows.\n\n" +
                        "Installs to: " + InstallDir + "\n" +
                        "No admin rights needed. Backups stay on your own drives.";
            info.ForeColor = Dim;
            info.Location = new Point(26, 66);
            info.Size = new Size(470, 100);
            Controls.Add(info);

            desktop = MakeCheck("Desktop shortcut", 172);
            launch = MakeCheck("Start Tortuga when done", 198);

            bar = new ProgressBar();
            bar.Location = new Point(26, 236);
            bar.Size = new Size(468, 12);
            bar.Style = ProgressBarStyle.Continuous;
            Controls.Add(bar);

            status = new Label();
            status.ForeColor = Dim;
            status.Location = new Point(26, 254);
            status.Size = new Size(470, 22);
            Controls.Add(status);

            go = new Button();
            go.Text = "INSTALL";
            go.FlatStyle = FlatStyle.Flat;
            go.FlatAppearance.BorderColor = Green;
            go.ForeColor = Green;
            go.BackColor = Color.Black;
            go.Location = new Point(374, 282);
            go.Size = new Size(120, 34);
            go.Click += delegate { Install(); };
            Controls.Add(go);
            AcceptButton = go;

            if (!TailscaleInstalled())
            {
                LinkLabel ts = new LinkLabel();
                ts.Text = "Optional: Tailscale lets family phones see the vault from anywhere. Get it (free)";
                ts.LinkColor = Color.FromArgb(140, 114, 88);
                ts.ForeColor = Color.FromArgb(140, 114, 88);
                ts.Location = new Point(26, 282);
                ts.Size = new Size(340, 40);
                ts.LinkArea = new LinkArea(ts.Text.Length - 10, 10);
                ts.LinkClicked += delegate { Process.Start("https://tailscale.com/download/windows"); };
                Controls.Add(ts);
            }
        }

        CheckBox MakeCheck(string text, int y)
        {
            CheckBox c = new CheckBox();
            c.Text = text;
            c.Checked = true;
            c.Location = new Point(26, y);
            c.AutoSize = true;
            c.ForeColor = Green;
            Controls.Add(c);
            return c;
        }

        static bool TailscaleInstalled()
        {
            return File.Exists("C:\\Program Files\\Tailscale\\tailscale.exe") ||
                   File.Exists("C:\\Program Files (x86)\\Tailscale\\tailscale.exe");
        }

        void Install()
        {
            go.Enabled = false;
            desktop.Enabled = launch.Enabled = false;
            bool wantDesktop = desktop.Checked, wantLaunch = launch.Checked;
            Thread t = new Thread(delegate()
            {
                try
                {
                    Work(wantDesktop);
                    Invoke((MethodInvoker)delegate
                    {
                        bar.Value = bar.Maximum;
                        status.Text = "Done.";
                        if (wantLaunch) Process.Start(Path.Combine(InstallDir, "Tortuga.exe"));
                        else MessageBox.Show("Tortuga is installed. Start it from the Start menu.", "Tortuga");
                        Close();
                    });
                }
                catch (Exception ex)
                {
                    Invoke((MethodInvoker)delegate
                    {
                        status.Text = "Failed.";
                        MessageBox.Show("Install failed: " + ex.Message, "Tortuga Setup", MessageBoxButtons.OK, MessageBoxIcon.Error);
                        go.Enabled = true;
                    });
                }
            });
            t.IsBackground = true;
            t.Start();
        }

        void Say(string text, int value)
        {
            BeginInvoke((MethodInvoker)delegate
            {
                status.Text = text;
                if (value >= 0) bar.Value = Math.Min(bar.Maximum, value);
            });
        }

        void Work(bool wantDesktop)
        {
            Say("Stopping any running Tortuga...", 0);
            StopRunning();

            // Replace program files only; the catalog lives in %LOCALAPPDATA%\Tortuga and is kept.
            if (Directory.Exists(InstallDir))
            {
                foreach (string sub in new string[] { "app", "runtime" })
                {
                    string p = Path.Combine(InstallDir, sub);
                    if (Directory.Exists(p)) Directory.Delete(p, true);
                }
            }
            Directory.CreateDirectory(InstallDir);

            using (Stream s = Assembly.GetExecutingAssembly().GetManifestResourceStream("payload.zip"))
            using (ZipArchive zip = new ZipArchive(s, ZipArchiveMode.Read))
            {
                int total = zip.Entries.Count, done = 0;
                Invoke((MethodInvoker)delegate { bar.Maximum = total + 5; });
                string root = Path.GetFullPath(InstallDir) + "\\";
                foreach (ZipArchiveEntry e in zip.Entries)
                {
                    string rel = e.FullName.Replace('/', '\\');
                    string dest = Path.GetFullPath(Path.Combine(InstallDir, rel));
                    if (!dest.StartsWith(root, StringComparison.OrdinalIgnoreCase)) continue; // zip-slip guard
                    if (rel.EndsWith("\\")) { Directory.CreateDirectory(dest); }
                    else
                    {
                        Directory.CreateDirectory(Path.GetDirectoryName(dest));
                        e.ExtractToFile(dest, true);
                    }
                    done++;
                    if (done % 25 == 0 || done == total) Say("Copying files " + done + " / " + total, done);
                }
            }

            Say("Adding shortcuts...", -1);
            string exe = Path.Combine(InstallDir, "Tortuga.exe");
            MakeShortcut(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "Tortuga.lnk"), exe);
            if (wantDesktop)
                MakeShortcut(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), "Tortuga.lnk"), exe);

            using (RegistryKey run = Registry.CurrentUser.CreateSubKey("Software\\Microsoft\\Windows\\CurrentVersion\\Run"))
                run.SetValue("Tortuga", "\"" + exe + "\" --tray");

            using (RegistryKey k = Registry.CurrentUser.CreateSubKey("Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Tortuga"))
            {
                k.SetValue("DisplayName", "Tortuga");
                k.SetValue("DisplayVersion", Version);
                k.SetValue("Publisher", "Tortuga");
                k.SetValue("DisplayIcon", exe);
                k.SetValue("InstallLocation", InstallDir);
                k.SetValue("UninstallString", "\"" + exe + "\" --uninstall");
                k.SetValue("URLInfoAbout", "https://github.com/Succuby/tortuga");
                k.SetValue("NoModify", 1, RegistryValueKind.DWord);
                k.SetValue("NoRepair", 1, RegistryValueKind.DWord);
                k.SetValue("EstimatedSize", (int)(DirSize(new DirectoryInfo(InstallDir)) / 1024), RegistryValueKind.DWord);
            }
        }

        static long DirSize(DirectoryInfo d)
        {
            long n = 0;
            foreach (FileInfo f in d.GetFiles("*", SearchOption.AllDirectories)) n += f.Length;
            return n;
        }

        static void StopRunning()
        {
            foreach (Process p in Process.GetProcessesByName("Tortuga")) { try { p.Kill(); p.WaitForExit(3000); } catch { } }
            foreach (Process p in Process.GetProcessesByName("javaw"))
            {
                try
                {
                    if (p.MainModule.FileName.StartsWith(InstallDir, StringComparison.OrdinalIgnoreCase)) { p.Kill(); p.WaitForExit(3000); }
                }
                catch { }
            }
        }

        static void MakeShortcut(string lnkPath, string target)
        {
            Type t = Type.GetTypeFromProgID("WScript.Shell");
            object shell = Activator.CreateInstance(t);
            object lnk = t.InvokeMember("CreateShortcut", BindingFlags.InvokeMethod, null, shell, new object[] { lnkPath });
            Type lt = lnk.GetType();
            lt.InvokeMember("TargetPath", BindingFlags.SetProperty, null, lnk, new object[] { target });
            lt.InvokeMember("WorkingDirectory", BindingFlags.SetProperty, null, lnk, new object[] { Path.GetDirectoryName(target) });
            lt.InvokeMember("IconLocation", BindingFlags.SetProperty, null, lnk, new object[] { target + ",0" });
            lt.InvokeMember("Description", BindingFlags.SetProperty, null, lnk, new object[] { "Tortuga - home backup vault" });
            lt.InvokeMember("Save", BindingFlags.InvokeMethod, null, lnk, null);
        }

        [STAThread]
        static void Main()
        {
            Application.EnableVisualStyles();
            Application.Run(new SetupForm());
        }
    }
}
