using Microsoft.EntityFrameworkCore;
using Tandem.Server.Data;
using Tandem.Server.Http;

namespace Tandem.Server.Devices;

public static class DeviceRules
{
    /// <summary>Config groups and vault items go only to devices that sync them; a Linux PC syncs saves only for now.</summary>
    public static async Task RequireSupportsConfigsAsync(TandemDbContext db, Guid deviceId, CancellationToken ct)
    {
        if (await db.Devices.AnyAsync(d => d.Id == deviceId && d.Platform == DeviceService.LinuxPlatform, ct))
            throw new ApiException(409, "not_supported_on_platform", "Linux devices sync saves only for now.");
    }
}
