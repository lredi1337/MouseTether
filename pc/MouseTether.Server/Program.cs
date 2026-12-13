using System.Windows;
using MouseTether.Server.UI;

namespace MouseTether.Server;

static class Program
{
    [STAThread]
    static int Main(string[] args)
    {
        using var mutex = new Mutex(true, @"Local\MouseTether.Server.SingleInstance", out bool first);

        var app = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
        app.Resources.MergedDictionaries.Add(new ResourceDictionary
        {
            Source = new Uri("pack://application:,,,/MouseTether;component/UI/Theme.xaml"),
        });
        app.DispatcherUnhandledException += (_, e) => { LogCrash(e.Exception); e.Handled = true; };
        AppDomain.CurrentDomain.UnhandledException += (_, e) => LogCrash(e.ExceptionObject as Exception);

        if (!first)
        {
            Dialog.Show(null, "MouseTether уже запущен. Ищите иконку в области уведомлений.", DialogKind.Info);
            return 1;
        }

        // настройки читаем только в единственном экземпляре: второй мог бы затереть файл
        var settings = AppSettings.Load();
        bool hidden = args.Any(a => a.Equals("--minimized", StringComparison.OrdinalIgnoreCase));
        MainWindow window;
        try { window = new MainWindow(settings, hidden); }
        catch (Exception ex)
        {
            LogCrash(ex);
            MessageBox.Show("MouseTether не смог запуститься.\n\n" + ex.Message + "\n\n" + Path.Combine(AppSettings.Dir, "error.log"), "MouseTether",
                MessageBoxButton.OK, MessageBoxImage.Error);
            return 2;
        }
        if (hidden) window.Init();
        else window.Show();
        app.Run();
        return 0;
    }

    static void LogCrash(Exception? ex)
    {
        try
        {
            Directory.CreateDirectory(AppSettings.Dir);
            File.AppendAllText(Path.Combine(AppSettings.Dir, "error.log"), $"[{DateTime.Now:O}] {ex}\n\n");
        }
        catch { }
    }
}
