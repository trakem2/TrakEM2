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
package mpicbg.trakem2.align.concurrent;

import ij.process.FloatProcessor;
import ini.trakem2.display.Layer;
import ini.trakem2.display.Patch;
import ini.trakem2.utils.Filter;

import java.awt.Rectangle;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

import mpicbg.ij.blockmatching.BlockMatching;
import mpicbg.trakem2.align.AlignmentUtils;
import mpicbg.trakem2.transform.ExportBestFlatImage;
import mpicbg.trakem2.util.Pair;

/**
 * Block-matching images of the layers of an elastic alignment, each
 * rendered and preprocessed once and shared by all pairs that use it.
 *
 * <p>Every layer is matched against up to {@code maxNumNeighbors} layers on
 * each side.  Rendering it and preparing it (smoothing, contrast
 * normalization, masking) for every pair repeated that work about
 * 2&times;{@code maxNumNeighbors} times.  This cache prepares a layer the
 * first time a pair asks for it and keeps it until the last pair that uses
 * it has called {@link #release(int)}.  With pairs submitted in layer
 * order, only a sliding window of layers is in memory at any time.</p>
 *
 * <p>Thread-safe.  Preparation runs in the thread of the first pair that
 * asks for a layer; pairs that ask while it is running wait for it.  It
 * never runs in a separate pool task, so a pair waiting for an image
 * cannot block the thread that should produce it.</p>
 */
public class BlockMatchingImageCache
{
	/**
	 * One layer, prepared for both roles in
	 * {@link BlockMatching#matchByMaximalPMCCFromPrepared}.  Only read once
	 * created, so it can be shared between threads.
	 */
	public static final class Prepared
	{
		/** for the source role: smoothed, normalized, NaN outside the mask */
		public final FloatProcessor source;
		/** for the target role: smoothed, normalized */
		public final FloatProcessor target;
		/** mask for the target role */
		public final FloatProcessor targetMask;

		Prepared( final FloatProcessor source, final FloatProcessor target, final FloatProcessor targetMask )
		{
			this.source = source;
			this.target = target;
			this.targetMask = targetMask;
		}
	}

	private final List< Layer > layerRange;
	private final Filter< Patch > filter;
	private final Rectangle box;
	private final double layerScale;

	private final ConcurrentHashMap< Integer, FutureTask< Prepared > > cache = new ConcurrentHashMap< Integer, FutureTask< Prepared > >();
	private final AtomicInteger[] remainingUses;

	/**
	 * @param layerRange the layers being aligned
	 * @param filter which patches to render
	 * @param box the region to render, in world coordinates
	 * @param layerScale scale at which layers are rendered
	 * @param uses for every index of {@code layerRange}, how many pairs will
	 *     use that layer and call {@link #release(int)} for it
	 */
	public BlockMatchingImageCache(
			final List< Layer > layerRange,
			final Filter< Patch > filter,
			final Rectangle box,
			final double layerScale,
			final int[] uses )
	{
		this.layerRange = layerRange;
		this.filter = filter;
		this.box = box;
		this.layerScale = layerScale;
		remainingUses = new AtomicInteger[ uses.length ];
		for ( int i = 0; i < uses.length; ++i )
			remainingUses[ i ] = new AtomicInteger( uses[ i ] );
	}

	/**
	 * The prepared images of layer {@code layerIndex}, preparing them now if
	 * no pair has done so yet.
	 */
	public Prepared get( final int layerIndex ) throws InterruptedException, ExecutionException
	{
		FutureTask< Prepared > task = cache.get( layerIndex );
		if ( task == null )
		{
			final Layer layer = layerRange.get( layerIndex );
			final FutureTask< Prepared > newTask = new FutureTask< Prepared >( new Callable< Prepared >()
			{
				@Override
				public Prepared call()
				{
					return prepare( layer, filter, box, layerScale );
				}
			} );
			task = cache.putIfAbsent( layerIndex, newTask );
			if ( task == null )
				task = newTask;
		}
		/* runs the preparation once; a no-op if it is running or done */
		task.run();
		return task.get();
	}

	/**
	 * A pair is done with layer {@code layerIndex}.  After the last pair, the
	 * images are dropped and can be garbage collected.
	 */
	public void release( final int layerIndex )
	{
		if ( remainingUses[ layerIndex ].decrementAndGet() <= 0 )
			cache.remove( layerIndex );
	}

	/**
	 * Render the patches of {@code layer} inside {@code box} at {@code scale},
	 * with an alpha mask in [0,1], and prepare both for block matching at
	 * scale 1.0 (the images are already at the block-matching resolution).
	 */
	public static Prepared prepare(
			final Layer layer,
			final Filter< Patch > filter,
			final Rectangle box,
			final double scale )
	{
		final Pair< FloatProcessor, FloatProcessor > image =
				new ExportBestFlatImage( AlignmentUtils.filterPatches( layer, filter ), box, 0, scale ).makeFlatFloatGrayImageAndAlpha();

		/* map alpha from 8-bit to [0..1] */
		final float[] alpha = ( float[] )image.b.getPixels();
		for ( int i = 0; i < alpha.length; ++i )
			alpha[ i ] = alpha[ i ] / 255f;

		return new Prepared(
				BlockMatching.prepareSource( image.a, image.b, 1.0 ),
				BlockMatching.prepareTarget( image.a, 1.0 ),
				BlockMatching.prepareTargetMask( image.b, 1.0 ) );
	}
}
