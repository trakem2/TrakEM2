/*-
 * #%L
 * TrakEM2 plugin for ImageJ.
 * %%
 * Copyright (C) 2005 - 2025 Albert Cardona, Stephan Saalfeld and others.
 * %%
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public
 * License along with this program.  If not, see
 * <http://www.gnu.org/licenses/gpl-3.0.html>.
 * #L%
 */
package ini.trakem2.parallel;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Default Executor Provider, which creates ExecutorServices from java.util.concurrent.Executors
 *
 * @author Larry Lindsey
 */
public class DefaultExecutorProvider extends ExecutorProvider
{

    public ExecutorService getService(int nThreads)
    {
        int nCpu = Runtime.getRuntime().availableProcessors();
        int poolSize = nCpu / Math.max(1, nThreads);
        return Executors.newFixedThreadPool(poolSize < 1 ? 1 : poolSize);
    }

    public ExecutorService getService(float fractionThreads)
    {
        // Each Callable needs fractionThreads of the machine, so run 1 / fractionThreads at once.
        // Not via getService((int)(fractionThreads * nCpu)): the truncation gave 0 threads per
        // Callable, and a division by zero, for some core counts (e.g. 1/41 on 41 cores) and for
        // fractions below 1/nCpu, and rounded the pool size (e.g. 1/3 on 8 cores ran 4 at once).
        int poolSize = fractionThreads > 0 ? (int)Math.round(1.0 / fractionThreads) : 1;
        return Executors.newFixedThreadPool(poolSize < 1 ? 1 : poolSize);
    }
}
